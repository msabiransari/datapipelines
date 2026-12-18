#!/usr/bin/env node
// The driver of the dashboard relay checking tool (issue #1121; see README.md in this directory).
//
// It spawns the stand-in (stand-in.mjs, which plays Datapipelines with one fixed behavior per
// dashboard id), points itself at a relay the team configured against that stand-in, and checks
// the transport rules the design record numbers R1, R6..R25 and S2..S5: the four routes relayed
// unchanged, the request header set, timings, disconnect, backpressure, the error envelope, the
// log line, and the client's public files. Rejection and access control (R2, R3, R4, R5) are the
// fixture regression suite's job, not this CLI's — by the owner's amendment this tool never
// probes a caller-supplied URL with a rejection. The end user's id (DP-End-User-Id, #1124) is
// fixture-owned the same way: the tool sends none and judges none, and prints R7.end-user MANUAL.
//
// Usage (see README.md for the full grammar):
//   node check.mjs --print-setup
//   node check.mjs --relay http://127.0.0.1:8080 [--base-path /B] [options]
//
// Exit codes: 0 every mandatory check passed; 1 a FAIL, or a mandatory check skipped or
// unverified, or a partial run (--only, --through-hops); 2 usage or setup failure (the relay
// could not be reached, the stand-in could not start).

import http from "node:http";
import https from "node:https";
import net from "node:net";
import crypto from "node:crypto";
import fs from "node:fs";
import { spawn } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import path from "node:path";

// -------------------------------------------------------------------------------------------------- args

function usage(msg) {
  if (msg) console.error(`dashboard-relay-check: ${msg}`);
  console.error(`usage:
  node check.mjs --print-setup [--stand-in-port N] [--observations <dir> --relay-build <sha256>]
  node check.mjs --relay <base-url> [--base-path <B>] [--stand-in-port N]
      [--sign-in-header 'Name: value'] [--second-sign-in-header 'Name: value']
      [--sign-in-cookie 'name=value'] [--anti-forgery-header 'Name: value']
      [--origin <origin>] [--log <file>]
      [--only R14,R16] [--slow] [--through-hops] [--json]
      [--expect-client-files] [--expect-pending-connect <port>]
      [--stand-in-tls-cert <pem> --stand-in-tls-key <pem>]
      [--stand-in-tls-untrusted-cert <pem> --stand-in-tls-untrusted-key <pem>]
      [--observations <dir> --relay-build <sha256>]`);
  process.exit(2);
}
const argv = process.argv.slice(2);
function argValue(name) {
  const i = argv.indexOf(name);
  if (i === -1) return undefined;
  const v = argv[i + 1];
  if (v === undefined || v.startsWith("--")) usage(`${name} needs a value`);
  return v;
}
function argFlag(name) { return argv.includes(name); }
if (argv.length === 0) usage("no arguments given");

const OPT = {
  printSetup: argFlag("--print-setup"),
  relay: argValue("--relay"),
  basePath: (argValue("--base-path") || "").replace(/\/+$/, ""),
  // Below every common Linux ephemeral-port start, so a plain `node check.mjs --relay ...` can
  // never race an outbound connection of some other process on the same box for this port.
  standInPort: Number(argValue("--stand-in-port") || "9361"),
  standInHost: argValue("--stand-in-host") || "127.0.0.1",
  signInHeader: argValue("--sign-in-header"),
  secondSignInHeader: argValue("--second-sign-in-header"),
  signInCookie: argValue("--sign-in-cookie"),
  antiForgery: argValue("--anti-forgery-header"),
  origin: argValue("--origin"),
  logFile: argValue("--log"),
  only: argValue("--only"),
  slow: argFlag("--slow"),
  throughHops: argFlag("--through-hops"),
  json: argFlag("--json"),
  expectClientFiles: argFlag("--expect-client-files"),
  expectPendingConnect: argValue("--expect-pending-connect"),
  standInTlsCert: argValue("--stand-in-tls-cert"),
  standInTlsKey: argValue("--stand-in-tls-key"),
  standInTlsUntrustedCert: argValue("--stand-in-tls-untrusted-cert"),
  standInTlsUntrustedKey: argValue("--stand-in-tls-untrusted-key"),
  observations: argValue("--observations"),
  relayBuild: argValue("--relay-build"),
};
if (OPT.basePath && !OPT.basePath.startsWith("/")) usage("--base-path must start with /");
if (OPT.standInTlsCert !== undefined && OPT.standInTlsKey === undefined) usage("--stand-in-tls-cert also needs --stand-in-tls-key");
if (OPT.standInTlsKey !== undefined && OPT.standInTlsCert === undefined) usage("--stand-in-tls-key also needs --stand-in-tls-cert");
if (OPT.standInTlsUntrustedCert !== undefined && OPT.standInTlsUntrustedKey === undefined) usage("--stand-in-tls-untrusted-cert also needs --stand-in-tls-untrusted-key");
if (OPT.standInTlsUntrustedKey !== undefined && OPT.standInTlsUntrustedCert === undefined) usage("--stand-in-tls-untrusted-key also needs --stand-in-tls-untrusted-cert");
if ((OPT.standInTlsUntrustedCert !== undefined || OPT.standInTlsUntrustedKey !== undefined) && OPT.standInTlsCert === undefined) {
  usage("--stand-in-tls-untrusted-cert needs the trusted pair too: pass --stand-in-tls-cert/--stand-in-tls-key as well");
}
if (OPT.expectPendingConnect && OPT.throughHops) usage("--expect-pending-connect is an upstream-reachability probe; it cannot combine with --through-hops");
if (OPT.expectPendingConnect) {
  // A bare port or a loopback host:port. The probe's pending listener is hosted by this tool on
  // the loopback interface, and the relay under test must point its upstream at it — a remote
  // host is the wrong fixture, and this tool never dials a caller-supplied remote address.
  let host = "127.0.0.1";
  let portText = OPT.expectPendingConnect;
  const i = portText.lastIndexOf(":");
  if (i !== -1) {
    host = portText.slice(0, i);
    portText = portText.slice(i + 1);
  }
  const port = Number(portText);
  const loopback = host === "127.0.0.1" || host === "localhost" || host === "::1";
  if (!loopback || !Number.isInteger(port) || port < 1 || port > 65535) {
    usage("--expect-pending-connect needs <port> or 127.0.0.1:<port> — the local listener this tool hosts for the relay's upstream to stay stuck dialing (point the relay's DP_BASE_URL at it)");
  }
  OPT.expectPendingConnectPort = port;
}
if (OPT.observations && !OPT.relayBuild) usage("--observations also needs --relay-build <sha256>");
if (!OPT.printSetup && !OPT.relay) usage("--relay is required (or --print-setup)");
// D7: the tool never needs a real dashboard key. A dpk_-shaped value pasted into any sign-in
// or anti-forgery option is refused before a single byte is sent to anyone.
for (const given of [OPT.signInHeader, OPT.secondSignInHeader, OPT.signInCookie, OPT.antiForgery]) {
  if (given && given.split(/[\s:;=]+/).some((tok) => tok.startsWith("dpk_"))) {
    usage("that option value looks like a real dashboard key — this tool never needs one (the relay under test holds its own key); give the sign-in your host uses");
  }
}

// The dashboard ids, the fake key and the byte pattern are duplicated in stand-in.mjs on
// purpose: this side regenerates and compares the bytes independently of anything the stand-in
// records about itself.
const UUID = "aaaaaaaa-aaaa-4aaa-8aaa-";
const ID = {
  main: UUID + "aaaaaaaaaa01",
  s400: UUID + "aaaaaaaaaa10", s403: UUID + "aaaaaaaaaa11", s404: UUID + "aaaaaaaaaa12",
  s409: UUID + "aaaaaaaaaa13", s429: UUID + "aaaaaaaaaa14", s500: UUID + "aaaaaaaaaa15",
  headersDelay: UUID + "aaaaaaaaaa20", silent: UUID + "aaaaaaaaaa21", destroy: UUID + "aaaaaaaaaa22",
  end: UUID + "aaaaaaaaaa23", heartbeat: UUID + "aaaaaaaaaa24", big: UUID + "aaaaaaaaaa25",
  redirect: UUID + "aaaaaaaaaa30", noHeaders: UUID + "aaaaaaaaaa31", trickle: UUID + "aaaaaaaaaa32",
  long: UUID + "aaaaaaaaaa33", idleReset: UUID + "aaaaaaaaaa34",
  hopHeartbeat: UUID + "aaaaaaaaaa35",
  r19: Array.from({ length: 20 }, (_, i) => UUID + "aaaaaaaaaa" + String(40 + i).padStart(2, "0")),
};
const STATUS_IDS = [ID.s400, ID.s403, ID.s404, ID.s409, ID.s429, ID.s500];
const FAKE_KEY = "relay-check-fake-key";
const MARKER = "relay-check-quiet-marker-7f3a";

// The deterministic byte pattern (duplicated from stand-in.mjs).
const CHUNK = 64 * 1024;
const BIG_TOTAL = 48 * 1024 * 1024;
const JS_SIZE = 3 * 1024 * 1024;
// S5's pause evidence is collected against an answer that cannot fit the kernel path between
// the relay and a stopped reader — the socket's send buffer plus the receive buffer, a few
// MiB even fully autotuned (~4-5 MiB measured on loopback under TLS pacing, where a 3 MiB
// asset fits the path whole and the writer never pauses). A per-socket receive window cannot
// be pinned from node (v24's net.Socket exposes no buffer-size setter), so the answer's size
// is what makes the pause a property. 16 MiB crosses the path with ~4x margin and still fits
// the fast self-test's 300 ms whole-answer deadline (the stand-in builds the body at startup,
// so the answer's clock pays only the transfer). The stand-in serves it at a font-pattern
// path — the only client-file shape the relay's S2 allowlist leaves with free segments —
// for this one exchange.
const PAUSE_EVIDENCE_PATH = "/vendor/fonts/relay-check/pause-evidence.bin";
const PAUSE_EVIDENCE_BYTES = 16 * 1024 * 1024;
function chunkBytes(index, size) {
  const buf = Buffer.allocUnsafe(size);
  let s = (0x9e3779b9 ^ ((index + 1) * 2654435761)) >>> 0;
  const next = () => { s ^= s << 13; s >>>= 0; s ^= s >>> 17; s ^= s << 5; s >>>= 0; return s; };
  for (let i = 0; i + 4 <= size; i += 4) buf.writeUInt32BE(next(), i);
  for (let i = size - (size % 4); i < size; i++) buf[i] = next() & 0xff;
  return buf;
}
function patternBody(index, size) {
  const parts = [];
  for (let off = 0; off < size; off += CHUNK) parts.push(chunkBytes(index + off / CHUNK, Math.min(CHUNK, size - off)));
  return Buffer.concat(parts);
}

// ----------------------------------------------------------------------------------------------- profile

// RELAY_CHECK_PROFILE=fast is for the self-test: every deadline shrinks to the fast relay
// timers (see README.md). The default is the production profile the record's rules number.
const PROFILE = process.env.RELAY_CHECK_PROFILE === "fast" ? "fast" : "full";
const T = PROFILE === "fast"
  ? {
    // relay timers of the fast profile: connect 100, headers/total/idle 300; tolerance 10/100
    connectMs: 100, headersMs: 300, answerMs: 300, silenceMs: 300, early: 10, late: 100,
    // R10.non-stream-total's own early tolerance. The other timers are judged on a close; this
    // one's lower bound is the write stamp of the last drip line that reached the check, which can only
    // under-read the cut, by however far delivery ran behind it on a busy host (#1320).
    answerEarly: 25,
    frameDeadline: 150,          // R14: a frame must land within 150 ms of its send stamp
    headersFirst: 150,           // R14: the browser must see headers within 150 ms
    bodyDelay: 250,              // stand-in's first body byte after headers (fast profile)
    r16AtOnce: 300, r16Cap: 3000, // R16 windows (heartbeat 100 ms in fast)
    hopHbWindow: 3000,           // H3 (C5, D5): the hop heartbeat-only stream's open window
    r23Ms: 2000,                 // R23: the abort is answered within 2 s
    blockStreamMs: 200, blockFileMs: 100, // R18/S5: the reader's block, under the silence cut
    // R18: how long the check waits for a stream's end after its last byte arrived — the tool's patience, no rule's deadline
    endWaitMs: 1000,
    acceptedBound: 32 * 1024 * 1024,       // the record's bound: < 32 MiB in the block. Absorption
    // is window-independent — it is both kernel socket buffers filling (bounded by tcp_rmem/tcp_wmem
    // autotuning, ~10-12 MiB under Linux defaults), not the block length; a relay that never pauses
    // reads the full 48 MiB well inside the 200 ms block.
    retainedBound: 1024 * 1024,           // 1 MiB is ample (record §4.5)
    r19ReadMs: 2000, slowGated: true,     // fast runs the slow-gated checks with fast deadlines
  }
  : {
    connectMs: 5000, headersMs: 60000, answerMs: 60000, silenceMs: 60000, early: 100, late: 1000,
    answerEarly: 100,            // R10.non-stream-total (see the fast profile); here the same as early
    frameDeadline: 150,
    headersFirst: 300,
    bodyDelay: 500,
    r16AtOnce: 1000, r16Cap: 10000,
    hopHbWindow: 90000,          // H3 (C5, D5): 90 s distinguishes a hop cutoff from the relay's 60 s idle
    r23Ms: 2000,
    blockStreamMs: 3000, blockFileMs: 3000,
    // R18: how long the check waits for a stream's end after its last byte arrived — the tool's patience, no rule's deadline
    endWaitMs: 10000,
    acceptedBound: 32 * 1024 * 1024,      // less than 32 MiB accepted upstream in the 3 s block
    retainedBound: 1024 * 1024,
    r19ReadMs: 2000, slowGated: OPT.slow, // without --slow the 60 s checks are SKIP (brief line 66)
  };

// ----------------------------------------------------------------------------------------------- results

const RULE_ORDER = [
  "R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9", "R10", "R11", "R12", "R13", "R14",
  "R15", "R16", "R17", "R18", "R19", "R20", "R21", "R22", "R23", "R24", "R25", "S2", "S3", "S4", "S5", "S6", "H3",
];
const ONLY_WANTED = OPT.only ? OPT.only.split(",").map((x) => x.trim().toUpperCase()).filter(Boolean) : null;
if (ONLY_WANTED) {
  const invalid = ONLY_WANTED.filter((r) => !RULE_ORDER.includes(r));
  if (invalid.length) usage(`--only names unknown rules: ${invalid.join(", ")}`);
}
const subs = [];
function sub(rule, id, status, text) { subs.push({ rule, id, status, text }); }
function aggregate(rule) {
  const mine = subs.filter((s) => s.rule === rule);
  if (mine.length === 0) return "—";
  if (mine.some((s) => s.status === "FAIL")) return "FAIL";
  if (mine.some((s) => s.status === "SKIP" || s.status === "UNVERIFIED")) return "SKIP";
  if (mine.some((s) => s.status === "PASS")) return "PASS";
  return "MANUAL";
}
const incomplete = [];
function incompleteReason(r) { if (!incomplete.includes(r)) incomplete.push(r); }

// ---------------------------------------------------------------------------------------------- http side

let relayUrl = null;
let relayPort = 0;
let relayOrigin = "";
let httpModule = http;
if (OPT.relay) {
  try { relayUrl = new URL(OPT.relay); } catch { usage(`--relay is not a URL: ${OPT.relay}`); }
  httpModule = relayUrl.protocol === "https:" ? https : http;
  relayPort = Number(relayUrl.port || (relayUrl.protocol === "https:" ? "443" : "80"));
  // C3: the origin every observation record must name — the relay's own scheme and host[:port].
  // Node never writes a default port into either URL.host or the Host header, so the record's
  // relay_base (built from req.socket.encrypted + req.headers.host) equals this for explicit
  // and default ports alike; anything else is a record from another relay.
  relayOrigin = `${relayUrl.protocol}//${relayUrl.host}`;
}

function headerPair(opt, name) {
  if (!opt) return null;
  const i = opt.indexOf(":");
  if (i === -1) usage(`--${name} must look like 'Name: value'`);
  return { name: opt.slice(0, i).trim(), value: opt.slice(i + 1).trim() };
}
const signIn = headerPair(OPT.signInHeader, "sign-in-header");
const secondSignIn = headerPair(OPT.secondSignInHeader, "second-sign-in-header");
const antiForgery = headerPair(OPT.antiForgery, "anti-forgery-header");

function apiPath(route, id, extra) {
  if (route === "abort") return `${OPT.basePath}/api/v1/dashboards/${id}/runtime/refreshes/${extra}/abort`;
  const p = `${OPT.basePath}/api/v1/dashboards/${id}/runtime/${route}`;
  return extra ? `${p}/${extra}` : p;
}
function filePath(rel) { return `${OPT.basePath}${rel}`; }

// Base headers the browser-side checker sends on every request.
function browserHeaders(route, opts) {
  const h = {
    accept: route === "visualizations" ? "text/event-stream" : "application/json",
    "accept-encoding": "gzip, br",
    "user-agent": "dashboard-relay-check/1",
  };
  const identity = (opts && opts.identity) || signIn;
  if (identity) h[identity.name] = identity.value;
  if (OPT.signInCookie) h.cookie = OPT.signInCookie;
  if (OPT.origin) { h.origin = OPT.origin; h.referer = `${OPT.origin}/dashboard`; }
  if (route !== "config" && route !== "file") h["content-type"] = "application/json";
  if ((opts && opts.method) === "POST" && antiForgery) h[antiForgery.name] = antiForgery.value;
  return h;
}

// One request against the relay. Records arrival times and chunk times; `ended` distinguishes a
// normal end ("end") from a cut ("error" — res aborted, socket reset, or close without end).
function apiRequest(route, id, opts) {
  const o = opts || {};
  const method = o.method || (route === "config" || route === "file" ? "GET" : "POST");
  const pathname = route === "file" ? filePath(id) : apiPath(route, id, o.refresh);
  const headers = { ...browserHeaders(route === "file" ? "file" : route, { ...o, method }), ...(o.headers || {}) };
  return new Promise((resolve) => {
    const t0 = Date.now();
    const hrNow = () => Number(process.hrtime.bigint()) / 1e6;
    let sentMono = null;
    let sentHr = null;
    let socketReady = false;
    let endDispatched = false;
    const stampSent = () => {
      const now = performance.now();
      const nowHr = hrNow();
      if (sentMono === null || now < sentMono) sentMono = now;
      if (sentHr === null || nowHr < sentHr) sentHr = nowHr;
    };
    const tryStampSent = () => {
      if (socketReady && endDispatched) stampSent();
    };
    const req = httpModule.request(
      { hostname: relayUrl.hostname, port: relayPort, path: pathname, method, headers },
      (res) => {
        const tHeaders = Date.now();
        const chunks = [];
        const marks = []; // the arrival time of each chunk, for parseFrames
        let bytes = 0;
        let tFirst = null;
        const hash = crypto.createHash("sha256");
        res.on("data", (c) => {
          const t = Date.now();
          if (tFirst === null) tFirst = t;
          chunks.push(c); marks.push(t); bytes += c.length; hash.update(c);
        });
        const settle = (ended, errCode) => {
          if (done) return;
          done = true;
          resolve({
            status: res.statusCode, headers: res.headers, chunks, marks, bytes, sha: hash.digest("hex"),
            ended, errCode: errCode || null, t0, sentMono, sentHr,
            endedMono: performance.now(), endedHr: hrNow(),
            tHeaders, tFirst, tEnd: Date.now(),
            body: () => Buffer.concat(chunks),
            text: () => Buffer.concat(chunks).toString("utf8"),
          });
        };
        let done = false;
        res.on("end", () => settle("end"));
        res.on("aborted", () => settle("error", "aborted"));
        res.on("error", (e) => settle("error", e.code || e.message));
        res.on("close", () => { if (!done && !res.readableEnded) settle("error", "closed"); });
        if (o.timeoutMs) req.setTimeout(o.timeoutMs, () => { settle("timeout", "timeout"); req.destroy(); });
      },
    );
    req.on("socket", (sock) => {
      const onReady = () => {
        socketReady = true;
        tryStampSent();
      };
      if (sock.encrypted) {
        if (sock.secureConnecting || sock.connecting) sock.once("secureConnect", onReady);
        else onReady();
      } else if (sock.connecting) {
        sock.once("connect", onReady);
      } else {
        onReady();
      }
    });
    const markSent = () => {
      stampSent();
    };
    req.on("error", (e) => {
      // A request that never got a response must fail the rule, not crash the check: resolve
      // the full answer shape with failure semantics (status 0, no headers, empty body).
      resolve({
        networkError: e.code || e.message, t0, sentMono, sentHr,
        endedMono: performance.now(), endedHr: hrNow(),
        ended: "error", status: 0, headers: {},
        chunks: [], marks: [], bytes: 0, sha: null, errCode: e.code || e.message, tEnd: Date.now(),
        body: () => Buffer.alloc(0), text: () => "",
      });
    });
    if (o.body !== undefined && o.body !== null) {
      if (o.chunked) {
        // a genuine two-chunk request: Transfer-Encoding: chunked, no Content-Length
        const half = Math.floor(o.body.length / 2);
        req.write(o.body.subarray(0, half));
        setTimeout(() => {
          try {
            endDispatched = true;
            tryStampSent();
            req.end(o.body.subarray(half), markSent);
          } catch { /* already gone */ }
        }, 30);
      } else {
        endDispatched = true;
        tryStampSent();
        req.end(o.body, markSent);
      }
    } else {
      endDispatched = true;
      tryStampSent();
      req.end(markSent);
    }
  });
}

// A controllable stream reader: pause/resume for R18, destroy for R16/R23, settle on end/error.
function openStream(route, id, opts) {
  const o = opts || {};
  const method = o.method || "POST";
  const pathname = route === "file" ? filePath(id) : apiPath(route, id, o.refresh);
  const headers = { ...browserHeaders(route === "file" ? "file" : route, { ...o, method }), ...(o.headers || {}) };
  const ctl = { chunks: [], marks: [], bytes: 0, ended: null, errCode: null, tHeaders: null, tFirst: null };
  // A stream the relay never answers must fail the rule, not crash the check: sha() exists from
  // the start and reports null until the response callback installs the real hash closure.
  ctl.sha = () => null;
  ctl.promise = new Promise((resolve) => {
    const t0 = Date.now();
    ctl.t0 = t0;
    const settle = (ended, errCode) => { if (ctl.ended) return; ctl.ended = ended; ctl.errCode = errCode || null; ctl.tEnd = Date.now(); resolve(ctl); };
    const req = httpModule.request(
      // agent:false for the pause-evidence exchange: the global agent keeps sockets alive
      // with whatever buffers a previous exchange autotuned them to; a fresh connection
      // starts from the host's initial (small) kernel buffers.
      { hostname: relayUrl.hostname, port: relayPort, path: pathname, method, headers, agent: o.freshSocket ? false : undefined },
      (res) => {
        ctl.res = res;
        ctl.req = req;
        ctl.status = res.statusCode;
        ctl.headers = res.headers;
        ctl.tHeaders = Date.now();
        const hash = crypto.createHash("sha256");
        res.on("data", (c) => {
          const t = Date.now();
          if (ctl.tFirst === null) ctl.tFirst = t;
          ctl.chunks.push(c); ctl.marks.push(t); ctl.bytes += c.length; hash.update(c);
        });
        ctl.sha = () => hash.digest("hex");
        res.on("end", () => settle("end"));
        res.on("aborted", () => settle("error", "aborted"));
        res.on("error", (e) => settle("error", e.code || e.message));
        res.on("close", () => { if (!ctl.ended && !res.readableEnded) settle("error", "closed"); });
        // Pause the reader before the first body event, for a caller that must hold the
        // stream paused from its very first byte. This runs in the headers callback, before
        // any data event is emitted. The SOCKET is paused too: a paused stream alone does
        // not stop node's HTTP parser from draining the socket, so the kernel receive
        // window would stay open and the transfer would flow on. A reader that stops
        // reading closes its window at the kernel; whether that fills the kernel path —
        // and forces the relay's write to pause — depends on the answer's size, which is
        // why the pause-evidence exchange fetches an answer that cannot fit it.
        if (o.pauseOnResponse) {
          res.pause();
          res.socket.pause();
          ctl.resume = () => { try { res.socket.resume(); } catch { /* already gone */ } res.resume(); };
        }
      },
    );
    // The idle budget must cover the wait BEFORE the answer too: arming it only from the
    // response callback (r2) left a relay that never answers holding the stream open forever,
    // hanging the whole check. Stream writes reset the idle clock, so the legitimate gaps
    // (heartbeats, the r19 read) stay far inside the +10 s slack every caller budgets.
    if (o.timeoutMs) req.setTimeout(o.timeoutMs, () => { settle("timeout", "timeout"); req.destroy(); });
    req.on("error", (e) => { ctl.networkError = e.code || e.message; ctl.ended = "error"; resolve(ctl); });
    ctl.destroy = () => { try { req.destroy(); } catch { /* already gone */ } };
    if (o.body !== undefined && o.body !== null) req.end(o.body); else req.end();
  });
  ctl.pause = () => { if (ctl.res) ctl.res.pause(); };
  ctl.resume = () => { if (ctl.res) ctl.res.resume(); };
  return ctl;
}

// Parse SSE frames out of recorded chunks. Each frame's completion time is the arrival time of
// the chunk that carried its terminating blank line; split frames and coalesced writes are
// reassembled by the byte walk, not by write boundaries. `marks[i]` is chunk i's arrival time.
function parseFrames(chunks, marks) {
  const frames = [];
  let text = "";
  const boundaries = []; // absolute offset of each chunk's end, and its arrival time
  let off = 0;
  for (let i = 0; i < chunks.length; i++) {
    text += chunks[i].toString("utf8");
    off += chunks[i].length;
    boundaries.push({ end: off, t: marks && i < marks.length ? marks[i] : null });
  }
  const tAt = (abs) => { for (const b of boundaries) if (abs <= b.end) return b.t; return null; };
  let start = 0;
  while (true) {
    const i = text.indexOf("\n\n", start);
    if (i === -1) break;
    const raw = text.slice(start, i);
    start = i + 2;
    if (!raw.startsWith("data:")) continue; // comments and keep-alives are not data frames
    const t = tAt(i + 2);
    let seq = null;
    let sentMs = null;
    try { const j = JSON.parse(raw.slice(5)); seq = j.seq; sentMs = j.sent_ms; } catch { /* not ours */ }
    frames.push({ raw, t, seq, sentMs });
  }
  return frames;
}

// ------------------------------------------------------------------------------- the stand-in and its records

let standInChild = null;
let standInErr = "";
let controlPort = 0;
let lastSeq = 0;
let runStartedAt = 0;
let filesOn = true; // S-files: does this relay serve the client's files? (set by the probe)
let obsActive = false; // R18/S5: the observation run was claimed (set by main once claimObservations agrees)
const seenRecords = [];

async function startStandIn() {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const standInArgs = ["--port", String(OPT.standInPort), "--host", OPT.standInHost, "--control-port", "0"];
  if (OPT.standInTlsCert && OPT.standInTlsKey) {
    standInArgs.push("--tls", "--tls-cert", OPT.standInTlsCert, "--tls-key", OPT.standInTlsKey);
  }
  if (OPT.standInTlsUntrustedCert && OPT.standInTlsUntrustedKey) {
    standInArgs.push("--tls-untrusted-cert", OPT.standInTlsUntrustedCert, "--tls-untrusted-key", OPT.standInTlsUntrustedKey);
  }
  standInChild = spawn(process.execPath, [path.join(here, "stand-in.mjs"), ...standInArgs], {
    env: { ...process.env, RELAY_CHECK_PROFILE: PROFILE },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let line = "";
  let err = "";
  const started = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`the stand-in did not start within 10 s: ${err || line}`)), 10000);
    standInChild.stdout.on("data", (d) => {
      line += d.toString();
      const m = line.match(/listening on (\S+) control 127\.0\.0\.1:(\d+)/);
      if (m) { clearTimeout(timer); controlPort = Number(m[2]); resolve(); }
    });
    standInChild.stderr.on("data", (d) => { err += d.toString(); standInErr += d.toString(); });
    standInChild.on("exit", (code) => { clearTimeout(timer); reject(new Error(`the stand-in exited with code ${code}: ${err || line}`)); });
  });
  try { await started; } catch (e) { usage(`could not start the stand-in: ${e.message}`); }
  process.on("exit", () => { try { standInChild.kill("SIGKILL"); } catch { /* gone */ } });
}

async function controlGet(pathname) {
  return await new Promise((resolve, reject) => {
    const req = http.request({ host: "127.0.0.1", port: controlPort, path: pathname, method: "GET" }, (res) => {
      let b = "";
      res.on("data", (c) => { b += c; });
      res.on("end", () => { try { resolve(JSON.parse(b)); } catch (e) { reject(e); } });
    });
    req.on("error", reject);
    req.end();
  });
}
async function controlPost(obj) {
  return await new Promise((resolve, reject) => {
    const req = http.request({ host: "127.0.0.1", port: controlPort, path: "/control", method: "POST" }, (res) => {
      let b = "";
      res.on("data", (c) => { b += c; });
      res.on("end", () => { try { resolve(JSON.parse(b)); } catch (e) { reject(e); } });
    });
    req.on("error", reject);
    req.end(JSON.stringify(obj));
  });
}
function mergeRecords(list) {
  // A record is identified by its seq; a later poll of the same request is a fresher snapshot
  // (closedAt, sentSha, sentBytes, drainWaits land after the first delivery), so replace in
  // place instead of appending a duplicate — the request counts stay exact.
  for (const r of list) {
    const i = seenRecords.findIndex((x) => x.seq === r.seq);
    if (i === -1) seenRecords.push(r); else seenRecords[i] = r;
  }
}
async function pollRecords() {
  const out = await controlGet(`/records?since=${lastSeq}`);
  mergeRecords(out.records);
  for (const r of out.records) lastSeq = Math.max(lastSeq, r.seq);
  return out;
}
// Fresh snapshots of every record for one id. The since-cursor never re-delivers a record, but
// a record's terminal fields (closedAt, sentSha) are set long after its first delivery — a
// reader that wants them must re-fetch by id, or it judges a stale mid-flight snapshot forever.
async function recordsNow(id) {
  const out = await controlGet(`/records?id=${encodeURIComponent(id)}&since=0`);
  mergeRecords(out.records);
  return out.records;
}
async function recordsFor(id) { return seenRecords.filter((r) => r.id === id); }

async function waitRecord(id, pred, timeoutMs) {
  const t0 = Date.now();
  for (;;) {
    const hits = await recordsNow(id);
    const hit = hits.find((r, idx, arr) => !pred || pred(r, idx, arr));
    if (hit) return hit;
    if (Date.now() - t0 > timeoutMs) return null;
    await delay(50);
  }
}

// #1195: the bound on waiting for a timer-cut record's upstream close (runTrickle's original 5 s).
const CLOSE_SETTLE_MS = 5000;
// The newest record for one id, with its upstream close settled. The stand-in stamps closedMono
// when the relay's upstream request closes, and that can reach it AFTER the browser has seen the
// end of the answer: the relay document (§5, end()) does not order the two. A timer-cut row that
// judged the first snapshot passed only relays that close upstream first. So it waits, bounded,
// for the close; a relay that never closes upstream still has none and is judged without it.
async function settledClose(id) {
  const rec = (await recordsFor(id)).at(-1);
  if (!rec || rec.closedMono != null) return rec;
  const targetSeq = rec.seq;
  return (await waitRecord(id, (r) => r.seq === targetSeq && r.closedMono != null, CLOSE_SETTLE_MS)) || (await recordsFor(id)).at(-1);
}

// -------------------------------------------------------------------------------------------------- main

// C4: the cooperative pending-connect fixture, hosted by this tool for --expect-pending-connect.
// The measured dial must stay pending — a listener whose ACCEPT QUEUE is full drops the SYN and
// the dial retransmits indefinitely — so the fixture is a child process that listens on the
// loopback interface with backlog 1 and blocks its own event loop, and this process fills the
// queue with held connections until a fresh dial really pends. Fill dials are held open
// (destroying one frees a slot); the whole fixture is torn down on every exit path. blockMs
// bounds the child's lifetime as a safety net only — the check's own request bounds govern the
// run.
let pendingFixtureChild = null;
let pendingFixtureFillers = [];

function stopPendingFixture() {
  for (const s of pendingFixtureFillers) { try { s.destroy(); } catch { /* gone */ } }
  pendingFixtureFillers = [];
  if (pendingFixtureChild) { try { pendingFixtureChild.kill("SIGKILL"); } catch { /* gone */ } }
  pendingFixtureChild = null;
}

async function startPendingFixture(port, blockMs) {
  const script = "const net=require('node:net');const fs=require('node:fs');" +
    "const srv=net.createServer(()=>{});" +
    "srv.on('error',e=>{try{fs.writeSync(2,String(e.code||e.message)+'\\n');}catch{/* pipe gone */}process.exit(3);});" +
    // the listener binds only on the event loop's next tick, and the loop freezes right after
    // the callback — so the READY signal itself must be a synchronous write from INSIDE the
    // 'listening' callback (bind proven), never an async process.stdout.write.
    `srv.listen({port:${port},host:'127.0.0.1',backlog:1},()=>{try{fs.writeSync(1,'READY\\n');}catch{/* pipe gone */}Atomics.wait(new Int32Array(new SharedArrayBuffer(4)),0,0,${blockMs});});`;
  pendingFixtureChild = spawn(process.execPath, ["-e", script], { stdio: ["ignore", "pipe", "pipe"] });
  let line = "";
  let err = "";
  const started = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`did not become ready within 10 s: ${err || line}`)), 10000);
    pendingFixtureChild.stdout.on("data", (d) => {
      line += d.toString();
      if (line.includes("READY")) { clearTimeout(timer); resolve(); }
    });
    pendingFixtureChild.stderr.on("data", (d) => { err += d.toString(); });
    pendingFixtureChild.once("exit", (code) => { clearTimeout(timer); reject(new Error(`the pending listener exited with code ${code}: ${err || line}`)); });
  });
  try { await started; } catch (e) { die(`dashboard-relay-check: could not host the pending-connect listener on 127.0.0.1:${port}: ${e.message}`); }
  process.on("exit", () => { if (pendingFixtureChild) { try { pendingFixtureChild.kill("SIGKILL"); } catch { /* gone */ } } });
}

// One bounded dial into the fixture. The queue-full state is exactly a dial that neither
// completes nor errors within the grace window (the kernel drops its SYN): "pending" is the
// PROOF the accept queue is full. A connected dial is a held slot — the caller keeps its socket
// open to occupy it — and an errored dial is a broken fixture. The relay's own dials are never
// made through this.
function fixtureDial(port, graceMs) {
  return new Promise((resolve) => {
    const s = net.connect({ host: "127.0.0.1", port });
    const settle = (r) => resolve(r);
    s.once("connect", () => settle({ state: "connected", socket: s }));
    s.once("error", (e) => { try { s.destroy(); } catch { /* gone */ } settle({ state: "errored", code: e.code || e.message }); });
    setTimeout(() => { try { s.destroy(); } catch { /* already gone */ } settle({ state: "pending" }); }, graceMs);
  });
}

// Fill the fixture's accept queue with held connections until a fresh dial stays pending within
// the grace: the kernel admits backlog+1 established-but-unaccepted connections (backlog 1 → two
// slots on Linux), so every connected dial is held open to occupy one, and a dial that stays
// pending proves the queue is full — after which the relay's own dials drop their SYNs and stay
// pending too. 32 is a generous ceiling for any kernel's notion of backlog.
async function fillPendingFixture(port, graceMs) {
  for (let i = 0; i < 32; i++) {
    const r = await fixtureDial(port, graceMs);
    if (r.state === "errored") die(`dashboard-relay-check: the pending-connect listener on 127.0.0.1:${port} refused a fill dial — it did not stay pending: ${r.code}`);
    if (r.state === "pending") return; // queue full — proven by this dial
    pendingFixtureFillers.push(r.socket); // connected: hold the slot
  }
  die(`dashboard-relay-check: could not fill the pending-connect listener's accept queue on 127.0.0.1:${port}`);
}

// Exit 2 for a setup problem that stops the run before any rule could be checked. The stand-in
// is already running by the time main() reaches its first exchange, so it is stopped here too —
// a bare process.exit would leave it behind as an orphan. The pending fixture gets the same
// treatment whenever it was started.
function die(msg) {
  console.error(msg);
  if (standInChild) { try { standInChild.kill("SIGKILL"); } catch { /* gone */ } }
  stopPendingFixture();
  process.exit(2);
}

// C6: the answer-envelope diff, shared by R20's judgment. What the upstream sent must arrive:
// the strict members deep-equal, no member appears or disappears on either side, and the D10
// replaceable texts (message, user_message, doc_url) at least exist, non-empty, on the browser
// side. u = the envelope the stand-in sent, b = the envelope the browser received.
// Structural equality for the immutable envelope members: recursive and key-order-insensitive,
// so a relay that re-serializes the upstream's JSON (member order is not a contract) still
// passes, while any changed value — nested or not — fails. JSON.stringify cannot do this:
// it is key-order-sensitive and silently equates distinct values that serialize alike.
function sameJson(a, b) {
  if (a === b) return true;
  if (Array.isArray(a) || Array.isArray(b)) {
    return Array.isArray(a) && Array.isArray(b) && a.length === b.length && a.every((v, i) => sameJson(v, b[i]));
  }
  if (a && b && typeof a === "object" && typeof b === "object") {
    const ka = Object.keys(a);
    const kb = Object.keys(b);
    return ka.length === kb.length && ka.every((k) => k in b && sameJson(a[k], b[k]));
  }
  return false;
}

function envelopeDiff(u, b) {
  const bad = [];
  for (const m of ["schema_version", "correlation_id"]) {
    if (!sameJson(u[m], b[m])) bad.push(`${m} differs`);
  }
  const ue = u.error || {};
  const be = b.error || {};
  for (const m of ["code", "details"]) if (!sameJson(ue[m], be[m])) bad.push(`error.${m} differs`);
  for (const m of ["message", "user_message"]) {
    if (typeof be[m] !== "string" || be[m] === "") bad.push(`error.${m} is not a non-empty string on the browser side`);
  }
  if (be.doc_url !== undefined && typeof be.doc_url !== "string") bad.push("error.doc_url is not a string");
  // doc_url may be removed (like user_message) or added by the host, but an upstream-sent one
  // may never be CHANGED: if both sides carry it, it must be the same value.
  if (ue.doc_url !== undefined && be.doc_url !== undefined && !sameJson(ue.doc_url, be.doc_url)) bad.push("error.doc_url differs (only removal is allowed)");
  // correlation_id is deliberately NOT allowed here: the reference relay never writes it
  // inside the error object (it rides the log line and the outer body member of success
  // answers), so a member appearing there is a fabricated one (the r20-extra-member plant).
  const allowedError = new Set(["code", "message", "details", "user_message", "doc_url"]);
  for (const k of Object.keys(be)) if (!(k in ue) && !allowedError.has(k)) bad.push(`error member '${k}' appeared that the stand-in did not send`);
  for (const k of Object.keys(ue)) if (!(k in be) && !["user_message", "doc_url"].includes(k)) bad.push(`error member '${k}' did not arrive`);
  for (const k of Object.keys(b)) if (k !== "error" && k !== "schema_version" && k !== "correlation_id" && !(k in u)) bad.push(`body member '${k}' appeared that the stand-in did not send`);
  for (const k of Object.keys(u)) if (k !== "error" && k !== "schema_version" && k !== "correlation_id" && !(k in b)) bad.push(`body member '${k}' did not arrive`);
  return bad;
}

async function main() {
  runStartedAt = Date.now();
  // --expect-pending-connect never reaches the stand-in: the relay's upstream is the tool's own
  // pending listener, so the run measures the one deadline and reports. The listener is started
  // and its accept queue filled BEFORE the first dial, so the relay's very first upstream
  // connection stays pending.
  if (!OPT.expectPendingConnect) {
    await startStandIn();
    await pollRecords();
  } else {
    await startPendingFixture(OPT.expectPendingConnectPort, 2 * (T.connectMs + T.late) + 30000);
    await fillPendingFixture(OPT.expectPendingConnectPort, 400);
  }

  // ---- probe: is the relay there, and is sign-in resolvable?
  // In probe mode the relay's upstream is the tool's pending listener; the probe fetch is
  // bounded by the connect ceiling plus a margin — a relay that never abandons the dial never
  // answers, and the fetch itself must not hang the run (apiRequest's timeout only arms once a
  // response arrives). A timed-out fetch is NOT fatal: the measurement below repeats the dial
  // and judges the never-gave-up outcome there.
  const probeMode = !!OPT.expectPendingConnect;
  const probeBound = probeMode ? T.connectMs + T.late + 2000 : T.headersMs + T.late + 5000;
  const probeT0 = Date.now();
  const probe = await Promise.race([
    apiRequest("config", ID.main, { timeoutMs: probeBound }),
    delay(probeBound + 2000).then(() => ({
      networkError: "timeout", t0: probeT0, tEnd: Date.now(), ended: "error", status: 0, headers: {},
      chunks: [], marks: [], bytes: 0, sha: null, errCode: "timeout",
      body: () => Buffer.alloc(0), text: () => "",
    })),
  ]);
  if (probe.networkError && !probeMode) {
    die(`dashboard-relay-check: could not reach the relay at ${OPT.relay}: ${probe.networkError}`);
  }
  if (!OPT.expectPendingConnect) await pollRecords();
  let probeCode = null;
  try { probeCode = JSON.parse(probe.text()).error.code; } catch { /* not an envelope */ }
  if (probe.status === 401 && probeCode === "proxy.unauthenticated" && !signIn && !OPT.signInCookie) {
    sub("R3", "R3", "SKIP", "your relay has no sign-in, or you did not tell the tool how to sign in");
    incompleteReason("R3 could not be checked (no sign-in given and the relay answers 401)");
    return report(); // every exchange would 401; the run stops here with an honest INCOMPLETE
  } else if (probe.status === 401) {
    die(`dashboard-relay-check: the relay answered 401 for the config route although a sign-in was given; check your sign-in option (body: ${probe.text().slice(0, 200)})`);
  } else if (probe.status === 404 && probeCode === "proxy.not_found") {
    die(`dashboard-relay-check: the relay answered 404 proxy.not_found for ${apiPath("config", ID.main)} — check --base-path`);
  }

  // The observation run is claimed once for the whole run; R18.retained, R18.release and
  // S5.pause-resume share it, and so does the pending-connect probe (a second claim would find
  // the manifest already renamed and fail).
  const obsClaim = OPT.observations ? claimObservations(OPT.observations, OPT.relayBuild) : null;
  obsActive = !!obsClaim; // the report's mandatory list grows to the observation-gated trio

  // --expect-pending-connect: the relay's upstream points at the tool's own pending listener,
  // and the one thing this mode measures is how long the relay held the dial before giving up —
  // read from the relay's own monotonic observation record (dial_start → released), never from
  // browser wall time, which cannot separate the dial from the queue and the answer write. The
  // measurement request is tokened when an observation claim exists so the record it leaves can
  // be found and bound; without --observations the duration cannot be measured and the check
  // says so (D6: an unmeasured property is UNVERIFIED, not passed).
  if (probeMode) {
    // Mint a fresh per-probe dashboard UUID so the relay's R24 log line (`g.dashboard`) carries
    // independent 128-bit evidence tying any single matching log line directly to THIS driven
    // probe request rather than a concurrent parameters exchange on ID.main.
    const probeDashboard = crypto.randomUUID();
    const token = obsClaim ? publishToken(OPT.observations, "R9.connect-timer", {
      request_id: "POST " + apiPath("parameters", probeDashboard).slice(OPT.basePath.length),
      route: "parameters", dashboard: probeDashboard, stream: false,
    }) : null;
    const bound = T.connectMs + T.late + 5000;
    const probePreWindowCorr = new Set();
    const probeLogStart = OPT.logFile ? (() => {
      try {
        const preBuf = fs.readFileSync(OPT.logFile);
        for (const line of preBuf.toString("utf8").split("\n")) {
          const trimmed = line.trim();
          if (!trimmed.startsWith("{")) continue;
          try {
            const g = JSON.parse(trimmed);
            if (typeof g.correlation === "string" && g.correlation) probePreWindowCorr.add(g.correlation);
          } catch { /* not JSON */ }
        }
        return preBuf.length;
      } catch {
        return 0;
      }
    })() : null;
    const t0 = Date.now();
    const answer = await Promise.race([
      apiRequest("parameters", probeDashboard, {
        body: JSON.stringify({ relay_check_case: token }),
        headers: token ? { "if-none-match": `relay-check-validator-${token}` } : {},
        timeoutMs: bound,
      }),
      delay(bound + 2000).then(() => ({
        networkError: "timeout", t0, tEnd: Date.now(), ended: "error", status: 0, headers: {},
        chunks: [], marks: [], bytes: 0, sha: null, errCode: "timeout",
        body: () => Buffer.alloc(0), text: () => "",
      })),
    ]);
    let code = null;
    try { code = JSON.parse(answer.text()).error.code; } catch { /* not an envelope */ }
    const floor = T.connectMs - T.early;
    const ceiling = T.connectMs + T.late;
    const envelopeOk = answer.status === 502 && code === "proxy.upstream_unreachable";
    let status;
    let text;
    if (answer.networkError && answer.networkError !== "timeout") {
      die(`dashboard-relay-check: could not reach the relay at ${OPT.relay}: ${answer.networkError}`);
    } else if (answer.networkError === "timeout") {
      status = "FAIL";
      text = `the relay never gave up within ${bound} ms — the connect deadline looks removed`;
    } else if (answer.status === 404 && code === "proxy.not_found") {
      status = "UNVERIFIED";
      text = `the relay refused the probe's per-run dashboard id ${probeDashboard} with 404 proxy.not_found — allow '*' on your test relay during --expect-pending-connect so the relay's log line is uniquely bound to the driven request`;
    } else if (answer.status !== 502 && answer.status !== 504) {
      status = "FAIL";
      text = `the relay answered ${answer.status} ${code || "(no envelope)"} — its upstream answered instead of staying pending; point the relay's upstream (DP_BASE_URL) at http://127.0.0.1:${OPT.expectPendingConnectPort}`;
    } else if (!token) {
      status = "UNVERIFIED";
      text = `the relay abandoned the pending upstream with ${answer.status} ${code}, but the dial's duration could not be measured without the relay's observation record — re-run with --observations <dir> (see README)`;
    } else {
      const rec = await waitForObservation(OPT.observations, token, bound);
      // The record binds to the DIAL, not just to the token: the exchange it must describe is
      // the one this mode issued — the parameters POST to `probeDashboard` above. Because
      // `probeDashboard` is minted fresh per probe run and carried on the HTTP request URL, the
      // relay's R24 log line (`g.dashboard === probeDashboard`) independently ties any matching
      // log line to THIS driven request rather than a concurrent parameters exchange on ID.main.
      const dialCorrelations = new Set();
      let probeAmbiguous = null;
      if (OPT.logFile && rec && probeLogStart !== null && typeof answer.status === "number" && answer.status > 0) {
        const deadline = Date.now() + 2000;
        let matchingLineCount = 0;
        const collectProbeLines = () => {
          let logBuf = null;
          try { logBuf = fs.readFileSync(OPT.logFile); } catch { return 0; }
          dialCorrelations.clear();
          let count = 0;
          if (logBuf !== null && logBuf.length >= probeLogStart) {
            const logText = logBuf.subarray(probeLogStart).toString("utf8");
            for (const line of logText.split("\n")) {
              const trimmed = line.trim();
              if (!trimmed.startsWith("{")) continue;
              try {
                const g = JSON.parse(trimmed);
                if (
                  g.route === "parameters" &&
                  g.dashboard === probeDashboard &&
                  g.status === answer.status &&
                  typeof g.correlation === "string" &&
                  g.correlation &&
                  !probePreWindowCorr.has(g.correlation)
                ) {
                  count++;
                  dialCorrelations.add(g.correlation);
                }
              } catch { /* not JSON */ }
            }
          }
          return count;
        };
        for (;;) {
          matchingLineCount = collectProbeLines();
          if (Date.now() > deadline) break;
          await delay(50);
        }
        const finalCount = collectProbeLines();
        matchingLineCount = Math.max(matchingLineCount, finalCount);
        if (matchingLineCount > 1 || dialCorrelations.size > 1) {
          probeAmbiguous = `the pending-connect window's log scan found ${Math.max(matchingLineCount, dialCorrelations.size)} parameters lines for dashboard ${JSON.stringify(probeDashboard)} completing with status ${answer.status}, and the driver issued exactly one probe request — which line is that request's own completion cannot be told apart, and an ambiguous association is never over-admitted`;
          dialCorrelations.clear();
        }
      }
      // C4 (r9): the correlations this scan found are the ones the token's exchange actually
      // traveled under — bound to the ledger entry before the record is read, so the token
      // names THIS dial's evidence, never another exchange's.
      bindTokenCorrelations(token, dialCorrelations);
      const bad = probeAmbiguous ? null : (rec ? validateObservation(rec, obsClaim, {
        token,
        case: "R9.connect-timer",
        request_id: "POST " + apiPath("parameters", probeDashboard).slice(OPT.basePath.length),
        route: "parameters",
        dashboard: probeDashboard,
        stream: false,
        ...(dialCorrelations.size > 0 ? { correlations: dialCorrelations } : {}),
      }) : "no observation record was left for this dial");
      let obsConflict = null;
      if (!probeAmbiguous && !bad && rec && dialCorrelations.size === 1) {
        const allObs = typeof readObservationRecords === "function" ? (readObservationRecords() || []) : [];
        const sameTokenCount = allObs.filter((r) => r && r.token === token).length;
        if (sameTokenCount > 1) {
          obsConflict = `records.jsonl holds ${sameTokenCount} observation records wearing this probe's token — one probe dial writes one tokened record`;
        } else if (
          allObs.some(
            (r) => r && r.token !== token && (r.correlation_id === rec.correlation_id || r.dashboard === probeDashboard),
          )
        ) {
          obsConflict = "another observation record in records.jsonl shares this probe's correlation or per-run dashboard id — an exchange recorded outside the tokened record cannot certify this dial";
        }
      }
      if (probeAmbiguous) {
        status = "UNVERIFIED";
        text = `the relay answered ${answer.status} ${code} and its record arrived, but ${probeAmbiguous}`;
      } else if (bad) {
        status = "UNVERIFIED";
        text = `the relay answered ${answer.status} ${code} but ${bad}`;
      } else if (obsConflict) {
        status = "UNVERIFIED";
        text = `the relay answered ${answer.status} ${code} and its record arrived, but ${obsConflict}`;
      } else if (dialCorrelations.size === 0) {
        // C4 (r7): the record arrived and validates, but the dial's correlation was never
        // bound to anything this run can see. The pending upstream never answers, so the 502
        // envelope carries no correlation id to read back, and the relay's log is the only
        // independent account of which correlation the dial owned — with no --log there is
        // none of it, and the record's own timeline cannot certify the deadline (the
        // round-6 probe-no-log counterexample passed here with the correlation never bound
        // at all; the round-6 probe-empty-log counterexample bound nothing the same way).
        status = "UNVERIFIED";
        text = `the relay answered ${answer.status} ${code} and its record arrived, but the dial's correlation could not be independently bound: the pending upstream never answers, so the envelope carries no correlation id to read back — the relay's log (--log <file>, with the parameters line for this dashboard) is the only independent account of which correlation the dial owned, and this run has none of it; the record's own timeline cannot certify the deadline (D6)`;
      } else {
        // C4 (r8): the event measurement schema applies to this record too — the pending
        // path's evidence is the same evidence the R18/S5 and TLS walks consume, and a record
        // that already lied about one measurement is not judgeable evidence of anything (the
        // r8 probe-invalid-completed and probe-invalid-read counterexamples: a completed
        // answer and a completed read with byte counts that cannot be true, in a record whose
        // deadline the probe then measured). The schema fires before the lifecycle reads
        // below, for the same reason the R18 walk refuses a lying record before it walks its
        // events.
        const events = rec.events;
        const schemaBad = validateEventMeasurements(events);
        const dialStarts = events.filter((e) => e.ev === "dial_start");
        const releases = events.filter((e) => e.ev === "released");
        const completed = events.find((e) => e.ev === "connected" || e.ev === "headers" || e.ev === "tls_verified" || e.ev === "tls_refused" || e.ev === "completed" || e.ev.startsWith("read_"));
        if (schemaBad) {
          status = "UNVERIFIED";
          text = `the relay answered ${answer.status} ${code} but its record is not judgeable evidence of this dial: ${schemaBad}`;
        } else if (completed) {
          status = "UNVERIFIED";
          text = "the relay's record shows a completed dial, not a pending one — a successful dial is not connect-deadline evidence; the fixture did not hold this dial";
        } else if (dialStarts.length === 0 || releases.length === 0) {
          status = "UNVERIFIED";
          text = `the relay's record for this dial has no ${dialStarts.length === 0 ? "dial_start" : "released"} event, so the duration cannot be measured`;
        } else if (dialStarts.length !== 1 || releases.length !== 1) {
          // C4 (r9): a pending dial is ONE dial and ONE release — dial_start, then released,
          // and nothing else, because a dial that never connected has no writer to pause and
          // no stage between the two. A record with a second copy of either (the r9
          // probe-duplicate-dial counterexample: a second dial_start measured as this dial's
          // own timeline) does not describe one dial at all, so the duration it yields is not
          // a measurement of anything.
          status = "UNVERIFIED";
          text = `the relay answered ${answer.status} ${code} but its record for this dial shows ${dialStarts.length} dial_start and ${releases.length} released events — a pending dial is exactly one dial_start and one release, so the record is not judgeable evidence of its duration`;
        } else if (events.indexOf(dialStarts[0]) > events.indexOf(releases[0])) {
          status = "UNVERIFIED";
          text = `the relay answered ${answer.status} ${code} but its record shows the release before the dial started, so the dial's duration is not judgeable evidence`;
        } else {
          // C4 (r9): between the one dial_start and the one release there must be NOTHING,
          // and nothing may follow the release: the dial never connected, so there is no
          // writer to pause, no headers to arrive, no read to complete (the r9
          // probe-write-after-release counterexample: a writer_paused event after the
          // release, measured as if the dial's own timeline had produced it).
          const foreignEv = events.find((e, i) => e && i !== events.indexOf(dialStarts[0]) && i !== events.indexOf(releases[0]));
          if (foreignEv) {
            status = "UNVERIFIED";
            text = `the relay answered ${answer.status} ${code} but its record for this dial shows a ${foreignEv.ev} event a pending dial cannot carry — the dial never connected, so there is no writer to pause and no stage may sit between dial_start and released or follow the release; the record is not judgeable evidence of its duration`;
          } else {
            const dialStart = dialStarts[0];
            const released = releases[0];
            const duration = released.mono_ms - dialStart.mono_ms;
            if (envelopeOk && duration >= floor && duration <= ceiling) {
              status = "PASS";
              text = `the upstream stayed pending ${duration} ms before the relay abandoned it with 502 proxy.upstream_unreachable (expected ${T.connectMs} ± ${T.early}/${T.late}, measured from the relay's own monotonic dial_start → released events)`;
            } else if (envelopeOk && duration < floor) {
              status = "FAIL";
              text = `the relay abandoned the pending dial after ${duration} ms, too early for the ${T.connectMs} ms ceiling (± ${T.early}/${T.late}) — either the connect deadline is configured too short, or the upstream refused instantly instead of staying pending (point the relay's DP_BASE_URL at the tool's listener on 127.0.0.1:${OPT.expectPendingConnectPort})`;
            } else if (envelopeOk) {
              status = "FAIL";
              text = `the relay abandoned the pending dial after ${duration} ms, too late for the ${T.connectMs} ms ceiling (± ${T.early}/${T.late}) — the deadline looks configured too long`;
            } else {
              status = "FAIL";
              text = `the relay cut its pending dial after ${duration} ms with 504 ${code} — the total-answer deadline fired first: the dial was still pending but the answer deadline (which starts at request time) is configured shorter than the connect ceiling`;
            }
          }
        }
      }
    }
    sub("R9", "R9.connect-timer", status, text);
    // The manifest's schedule is a contract here too: a scoped run says honestly which promised
    // cases it did not exercise.
    for (const c of obsClaim ? obsClaim.schedule : []) {
      if (c !== "R9.connect-timer") incompleteReason(`the manifest's ${c} case never ran in this run`);
    }
    incompleteReason("the run stopped after the connect-deadline probe (--expect-pending-connect)");
    stopPendingFixture();
    return report({ probeUniverse: true });
  }

  // Every answer the browser side saw, for the passive rules (R6, R12, R21). The body text is
  // kept only for small answers (the 3 MiB file pattern is compared byte for byte by S2 instead).
  const seenAnswers = [];
  function remember(answer, opts) {
    const o = opts || {};
    let bodyText = o.bodyText !== undefined ? o.bodyText : null;
    if (bodyText === null && typeof answer.text === "function" && answer.bytes <= 65536) {
      try { bodyText = answer.text(); } catch { /* not readable */ }
    }
    seenAnswers.push({
      context: o.context || "", status: answer.status, headers: answer.headers,
      contentType: (answer.headers && answer.headers["content-type"]) || "",
      bodyText, relayMade: !!o.relayMade,
    });
  }

  // ===================================================================== the exchanges of this run
  // C5: the checks below are grouped into named exchanges. An unscoped run performs them all;
  // --only performs an exchange when one of its rules is wanted (an exchange's dependencies join
  // it); --through-hops performs only the hop-relevant ones, so a person behind a buffering or
  // compressing hop still sees the stream rules judged honestly, scoped to what ran. The rules an
  // exchange serves include the passive rules that judge its evidence, and the set also answers
  // the passive block's "did the evidence this rule judges even run" question.
  const EXCHANGES = [
    { key: "R1-routes", rules: ["R1", "R6", "R12", "R15", "H3"], deps: [] },
    { key: "mainStream", rules: ["R1", "R12", "R13", "R15", "H3"], deps: [] },
    { key: "R7-rich", rules: ["R7"], deps: [] },
    { key: "R8-bodies", rules: ["R8"], deps: [] },
    { key: "R11-statuses", rules: ["R11", "R12", "R15", "R20", "H3"], deps: [] },
    { key: "R9R10", rules: ["R9", "R10", "R21"], deps: [] },
    { key: "R17", rules: ["R17"], deps: [] },
    { key: "R14", rules: ["R14", "R15", "H3"], deps: ["mainStream"] },
    { key: "R23", rules: ["R23"], deps: [] },
    { key: "R16", rules: ["R16"], deps: [] },
    // C5 (D5): the hop check's own heartbeat-only stream. hopOnly scopes it to the hop check
    // itself (--through-hops or --only H3): a plain full run owes no hop verdict, so it does
    // not pay the 90 s window.
    { key: "H3-heartbeat", rules: ["H3"], deps: [], hopOnly: true },
    { key: "R18", rules: ["R18"], deps: [] },
    { key: "R19", rules: ["R19"], deps: [] },
    { key: "R25", rules: ["R25"], deps: [] },
    { key: "S-files", rules: ["S2", "S3", "S4", "S5"], deps: [] },
  ];
  const HOPS_KEYS = new Set(["R1-routes", "mainStream", "R11-statuses", "R14", "R9R10", "R16", "H3-heartbeat"]);
  const RUNS = new Set();
  for (const x of EXCHANGES) {
    const on = x.hopOnly
      ? OPT.throughHops || (ONLY_WANTED && ONLY_WANTED.includes("H3"))
      : OPT.throughHops
        ? HOPS_KEYS.has(x.key)
        : !ONLY_WANTED || x.rules.some((r) => ONLY_WANTED.includes(r));
    if (on) RUNS.add(x.key);
  }
  // A selected exchange's dependencies join the run, so its evidence exists (R14 needs the main
  // stream). The fixpoint covers a chain in one pass structure.
  for (let changed = true; changed;) {
    changed = false;
    for (const x of EXCHANGES) if (RUNS.has(x.key)) for (const d of x.deps) if (!RUNS.has(d)) { RUNS.add(d); changed = true; }
  }
  const scopedWhy = OPT.throughHops ? "--through-hops: only the hop-relevant exchanges ran" : "--only";

  // ============================================================================ R1 — the four routes, unchanged
  const identities = [{ label: "the sign-in you gave", identity: signIn || null }];
  if (secondSignIn) identities.push({ label: "the second sign-in", identity: secondSignIn });

  let r1Visualizations = null;
  if (RUNS.has("R1-routes")) {
    // One sub per route (C2: an id records exactly once). Every identity's evidence lands in the
    // text and the verdict is the AND of them — a route that works for only one sign-in fails.
    const r1Results = [];
    for (const { label, identity } of identities) {
      const cfg = await apiRequest("config", ID.main, { identity, timeoutMs: T.headersMs + T.late + 5000 });
      await pollRecords();
      const cfgRec = (await recordsFor(ID.main)).at(-1);
      const okCfg = cfg.status === 200 && cfgRec && cfgRec.method === "GET"
        && cfgRec.path === apiPath("config", ID.main).slice(OPT.basePath.length);
      if (cfg.status === 200 && cfg.bytes > 0) remember(cfg, { context: "R1.config" });

      const body = Buffer.from(JSON.stringify({ selection: { region: "north", marker: MARKER } }));
      const par = await apiRequest("parameters", ID.main, { identity, body, timeoutMs: T.answerMs + T.late + 5000 });
      await pollRecords();
      const parRec = (await recordsFor(ID.main)).at(-1);
      const okPar = par.status === 200 && parRec && parRec.method === "POST"
        && parRec.path === apiPath("parameters", ID.main).slice(OPT.basePath.length)
        && parRec.bodySha === crypto.createHash("sha256").update(body).digest("hex");
      if (par.status === 200) remember(par, { context: "R1.parameters" });

      const refresh = crypto.randomUUID();
      const ab = await apiRequest("abort", ID.main, { identity, refresh, method: "POST", timeoutMs: T.answerMs + T.late + 5000 });
      await pollRecords();
      const abRec = (await recordsFor(ID.main)).at(-1);
      const okAb = ab.status === 200 && abRec && abRec.method === "POST"
        && abRec.path === apiPath("abort", ID.main, refresh).slice(OPT.basePath.length);

      r1Results.push([
        { id: "R1.config", ok: okCfg, text: `${label}: GET config answered ${cfg.status}; the stand-in saw ${cfgRec ? `${cfgRec.method} ${cfgRec.path}` : "nothing"}` },
        { id: "R1.parameters", ok: okPar, text: `${label}: POST parameters answered ${par.status}; the body ${okPar && parRec.bodySha ? "passed byte for byte" : "did not pass byte for byte"}` },
        { id: "R1.abort", ok: okAb, text: `${label}: POST abort answered ${ab.status}; the stand-in saw ${abRec ? `${abRec.method} ${abRec.path}` : "nothing"}` },
      ]);
    }
    const r1Flat = r1Results.flat();
    for (const id of ["R1.config", "R1.parameters", "R1.abort"]) {
      const mine = r1Flat.filter((r) => r.id === id);
      sub("R1", id, mine.every((r) => r.ok) ? "PASS" : "FAIL", mine.map((r) => r.text).join("; "));
    }
  }

  // R1.visualizations: the main stream is its own exchange — it doubles as the R13/R14 evidence,
  // so a scoped run can select it (and, through R14's dependency, the frame checks) without the
  // route probes above.
  if (RUNS.has("mainStream")) {
    r1Visualizations = openStream("visualizations", ID.main, { body: "{}", timeoutMs: 20000 + 20 * 100 + 5000 });
    await r1Visualizations.promise;
    await pollRecords();
    const rec = (await recordsFor(ID.main)).find((r) => r.path.includes("/runtime/visualizations"));
    sub("R1", "R1.visualizations", r1Visualizations.status === 200 && rec ? "PASS" : "FAIL",
      `POST visualizations answered ${r1Visualizations.status}; the stand-in ${rec ? "saw the request" : "saw nothing"}`);
  } else {
    sub("R1", "R1.visualizations", "SKIP", `scoped out of this run (${scopedWhy})`);
  }

  // ============================================================================ R7 — the request header set
  // One rich request carrying everything the browser might send that must not travel.
  const richHeaders = {
    cookie: "relay-check-session=1",
    "last-event-id": "7",
    "x-forwarded-for": "10.0.0.1",
    forwarded: "for=10.0.0.1",
    referer: OPT.origin ? `${OPT.origin}/dashboard` : "http://relay-check.invalid/dashboard",
    origin: OPT.origin || "http://relay-check.invalid",
    "dp-nonsense": "browser-supplied-nonsense",
    ...(antiForgery ? { [antiForgery.name]: antiForgery.value } : {}),
  };
  const richBody = Buffer.from(JSON.stringify({ selection: { region: "south" } }));
  if (RUNS.has("R7-rich")) {
    const rich = await apiRequest("parameters", ID.main, { body: richBody, headers: richHeaders, timeoutMs: T.answerMs + T.late + 5000 });
    await pollRecords();
    remember(rich, { context: "R7.rich" });
  }
  // The closed-set check itself runs at the end, over every API record of this run (r7Check below).

  // ============================================================================ R8 — the body, byte for byte
  const atLimit = Buffer.alloc(262144, 0x61);
  atLimit.write(MARKER, 1000, "utf8");
  if (RUNS.has("R8-bodies")) {
    const r8a = await apiRequest("parameters", ID.main, { body: atLimit, timeoutMs: T.answerMs + T.late + 5000 });
    await pollRecords();
    const r8aRec = (await recordsFor(ID.main)).at(-1);
    sub("R8", "R8.at-limit-declared", r8a.status === 200 && r8aRec && r8aRec.bodySha === crypto.createHash("sha256").update(atLimit).digest("hex") ? "PASS" : "FAIL",
      `a 262,144-byte body with Content-Length declared: answered ${r8a.status}, the stand-in saw ${r8aRec ? r8aRec.bodyLen : "no"} bytes`);
    const r8b = await apiRequest("parameters", ID.main, { body: atLimit, chunked: true, timeoutMs: T.answerMs + T.late + 5000 });
    await pollRecords();
    const r8bRec = (await recordsFor(ID.main)).at(-1);
    sub("R8", "R8.at-limit-chunked", r8b.status === 200 && r8bRec && r8bRec.bodySha === crypto.createHash("sha256").update(atLimit).digest("hex") ? "PASS" : "FAIL",
      `the same body sent in two chunks (Transfer-Encoding): answered ${r8b.status}, the stand-in saw ${r8bRec ? r8bRec.bodyLen : "no"} bytes`);
    sub("R8", "R8.over-limit", "MANUAL",
      "a body above 262,144 bytes is refused with 413 proxy.body_too_large before any upstream call — checked by the fixture regression suite, not this CLI (the owner's amendment)");
  }

  // ============================================================================ R11 — the status passes
  // Hoisted beside statusAnswers: R20 (a sibling block) judges the same answers and needs the map.
  const statusAnswers = [];
  const expectedStatus = { [ID.s400]: 400, [ID.s403]: 403, [ID.s404]: 404, [ID.s409]: 409, [ID.s429]: 429, [ID.s500]: 500 };
  if (RUNS.has("R11-statuses")) {
    for (const sid of STATUS_IDS) {
      const a = await apiRequest("config", sid, { timeoutMs: T.answerMs + T.late + 5000 });
      statusAnswers.push({ sid, a });
      remember(a, { context: "R11.status" });
      await pollRecords();
    }
    const okStatuses = statusAnswers.every(({ sid, a }) => a.status === expectedStatus[sid]);
    sub("R11", "R11.statuses", okStatuses ? "PASS" : "FAIL",
      `the stand-in answered ${statusAnswers.map(({ sid, a }) => a.status).join(", ")}; the browser saw the same`);
  }

  // R20 — a refusal passes with its status, headers and body (D10 aside).
  if (RUNS.has("R11-statuses")) {
    const bad = [];
    for (const { sid, a } of statusAnswers) {
      const rec = (await recordsFor(sid)).at(-1);
      const upstream = rec && rec.answerBody ? Buffer.from(rec.answerBody, "base64").toString("utf8") : null;
      if (!upstream) { bad.push(`${a.status}: the stand-in did not record the answer body`); continue; }
      let u = null;
      let b = null;
      try { u = JSON.parse(upstream); b = JSON.parse(a.text()); } catch { bad.push(`${a.status}: the body is not JSON`); continue; }
      if (a.status !== expectedStatus[sid]) { bad.push(`${sid}: status ${a.status} not ${expectedStatus[sid]}`); continue; }
      const h = a.headers;
      if (h["content-type"] !== "application/json") bad.push(`${a.status}: content-type ${h["content-type"]}`);
      if (sid === ID.s429 && h["retry-after"] !== "7") bad.push(`429: retry-after ${h["retry-after"]}`);
      if (sid === ID.s429 && h["dp-correlation-id"] !== "standin-corr-14") bad.push(`429: dp-correlation-id ${h["dp-correlation-id"]}`);
      for (const problem of envelopeDiff(u, b)) bad.push(`${a.status}: ${problem}`);
    }
    sub("R20", "R20.error-passage", bad.length === 0 ? "PASS" : "FAIL",
      bad.length === 0 ? "six refusal answers passed with status, Content-Type, Retry-After and body; the texts may differ (D10)" : bad.join("; "));
  } else {
    sub("R20", "R20.error-passage", "SKIP", `scoped out of this run (${scopedWhy})`);
  }

  // ============================================================================ R9 — connect, redirect, headers deadline
  if (RUNS.has("R9R10")) {
    const r9redirect = await apiRequest("config", ID.redirect, { timeoutMs: T.headersMs + T.late + 5000 });
    await pollRecords();
    const secondRecords = seenRecords.filter((r) => r.id === "second");
    let r9redirectCode = null;
    try { r9redirectCode = JSON.parse(r9redirect.text()).error.code; } catch { /* not an envelope */ }
    sub("R9", "R9.redirect", r9redirect.status === 502 && r9redirectCode === "proxy.upstream_invalid" && secondRecords.length === 0 ? "PASS" : "FAIL",
      `the stand-in answered 302; the relay must not follow it — browser saw ${r9redirect.status} ${r9redirectCode || "(no envelope)"}; the redirect target was asked ${secondRecords.length} times`);
    remember(r9redirect, { context: "R9.redirect", relayMade: true });
  }

  // R9.no-headers + R10 are slow-gated (brief line 66).
  // Both clocks are measured strictly on stand-in's own intra-process performance.now() timeline
  // (excluding pre-relay delay and downstream browser return travel, C4):
  // - R9.no-headers starts once the upstream connection is usable (after TCP connect and any TLS
  //   handshake, docs/dashboard-relay.md §4 & §7), using connMono..closedMono.
  // - R10.non-stream-total starts at the upstream request's dial ("the dial included", §4–§5),
  //   using acceptMono..closedMono so TLS handshake and post-connect request write are included.
  async function runNoHeaders() {
    // C4: the stimulus is a STREAM on the visualizations route. Only the relay's headers
    // deadline can cut a stream that has not answered yet — the answer deadline arms on the
    // upstream's response and the silence limit on its last byte — so a short answer timer can
    // no longer satisfy this check (the r2 config-route stimulus let it through).
    const s = openStream("visualizations", ID.noHeaders, { body: "{}", timeoutMs: T.headersMs + T.late + 10000 });
    await s.promise;
    await pollRecords();
    const rec = await settledClose(ID.noHeaders);
    let code = null;
    try { code = JSON.parse(Buffer.concat(s.chunks).toString("utf8")).error.code; } catch { /* not an envelope */ }
    // C4: the browser-side clock includes the answer's travel back; the stand-in's post-connect
    // clock (connection complete to upstream close) is the honest measurement of R9's headers cut.
    const startMono = rec ? (rec.connMono ?? rec.mono) : null;
    const cutAt = rec && startMono != null && rec.closedMono != null ? rec.closedMono - startMono : null;
    const inWindow = cutAt !== null && cutAt >= T.headersMs - T.early && cutAt <= T.headersMs + T.late;
    const answered = s.status !== null && s.status !== undefined;
    const ok = answered && s.status === 504 && code === "proxy.upstream_timeout" && rec && rec.answerStatus === null && inWindow;
    sub("R9", "R9.no-headers", ok ? "PASS" : "FAIL",
      answered
        ? `the stand-in accepted and never answered; the relay cut at ${cutAt === null ? "?" : cutAt} ms (expected ${T.headersMs} ± ${T.early}/${T.late}) with ${s.status} ${code || "(no envelope)"}`
        : `the stand-in accepted and never answered; the relay never cut within ${T.headersMs + T.late} ms — the headers deadline is gone`);
    // No answer, nothing to remember: a remembered null-status pseudo-answer would trip R21's
    // envelope walk, which only ever wants real relay answers.
    if (answered) {
      remember(s, { context: "R9.no-headers", relayMade: true, bodyText: code !== null ? Buffer.concat(s.chunks).toString("utf8") : null });
    }
  }
  async function runTrickle() {
    const a = await apiRequest("parameters", ID.trickle, { body: "{}", timeoutMs: T.answerMs + T.late + 10000 });
    await pollRecords();
    const rec = await settledClose(ID.trickle);
    const startMono = rec ? (rec.mono ?? rec.acceptMono) : null;
    const standInCut = rec && startMono != null && rec.closedMono != null ? rec.closedMono - startMono : null;
    const clientCut = a.sentMono != null && a.endedMono != null ? a.endedMono - a.sentMono : null;
    // Certify the R10 window causally against the dial-inclusive timer contract (§4–§5):
    // - `t_req` (when the relay starts R10 after reading `{}` and before dialing) lies in
    //   `[reqFloorHr, startHr]`, where `reqFloorHr` comes from client connected-socket dispatch
    //   (`a.sentHr`) and `startHr` is stand-in HTTP request arrival (`rec.reqHr`, never an
    //   earlier pre-warmed TCP accept timestamp that can precede `t_req`).
    // - `t_cut` lies in `[lastPassedWriteHr, min(rec.closedHr, a.endedHr)]`, where
    //   `lastPassedWriteHr` comes strictly from complete CSPRNG-authenticated 1 KiB drip lines
    //   that actually arrived at the checker (never unreceived post-cut write attempts).
    // Consequently `provenOpenCut = lastPassedWriteHr - startHr` is an exact causal lower bound on
    // `t_cut - t_req` (proving `FAIL` when `> ceiling` and certifying the floor when `>= floor`),
    // while `dialCloseUpper = min(rec.closedHr, a.endedHr) - reqFloorHr` is a dial-inclusive causal
    // upper bound (proving an early-cut `FAIL` only when `< floor`).
    const inferredSentHr =
      a.sentHr != null
        ? a.sentHr
        : a.endedHr != null && clientCut !== null
          ? a.endedHr - clientCut
          : null;
    const startHr = rec ? (rec.reqHr ?? rec.acceptHr) : null;
    const reqFloorHr =
      inferredSentHr !== null && startHr != null
        ? Math.min(inferredSentHr, startHr)
        : inferredSentHr ?? startHr;
    const rawBody =
      typeof a.text === "function"
        ? a.text()
        : typeof a.text === "string"
          ? a.text
          : Array.isArray(a.chunks)
            ? Buffer.concat(a.chunks.map((c) => (Buffer.isBuffer(c) ? c : Buffer.from((c && c.data) || [])))).toString("utf8")
            : "";
    const hasWitnessTable =
      Boolean(
        startHr != null &&
        rec &&
        Array.isArray(rec.trickleTokens) &&
        Array.isArray(rec.trickleWriteHrs) &&
        rec.trickleTokens.length > 0 &&
        rec.trickleTokens.length === rec.trickleWriteHrs.length,
      );
    const padExpected = "x".repeat(999);
    const expectedLine = (idx) => `${rec.trickleTokens[idx]}:${String(idx).padStart(6, "0")}:${padExpected}`;
    let witnessIntact = false;
    let provenOpenCut = null;
    if (hasWitnessTable && a.status === 200 && a.bytes > 0 && rawBody.length > 0) {
      const nlIdx = rawBody.lastIndexOf("\n");
      const completeLines = nlIdx >= 0 ? rawBody.slice(0, nlIdx).split("\n") : [];
      const trailing = nlIdx >= 0 ? rawBody.slice(nlIdx + 1) : rawBody;
      let valid = completeLines.length <= rec.trickleTokens.length;
      for (let j = 0; valid && j < completeLines.length; j++) {
        if (completeLines[j] !== expectedLine(j) || typeof rec.trickleWriteHrs[j] !== "number") {
          valid = false;
        }
      }
      if (valid && trailing.length > 0) {
        if (
          completeLines.length >= rec.trickleTokens.length ||
          !expectedLine(completeLines.length).startsWith(trailing)
        ) {
          valid = false;
        }
      }
      witnessIntact = valid;
      if (valid && completeLines.length > 0) {
        provenOpenCut = Math.max(0, rec.trickleWriteHrs[completeLines.length - 1] - startHr);
      }
    }
    const hrCloseCut =
      startHr != null && rec && rec.closedHr != null && a.endedHr != null
        ? Math.min(rec.closedHr, a.endedHr) - startHr
        : null;
    const closeUpper =
      standInCut !== null && hrCloseCut !== null
        ? Math.min(standInCut, hrCloseCut)
        : standInCut;
    const hrDialCloseUpper =
      reqFloorHr != null && rec && rec.closedHr != null && a.endedHr != null
        ? Math.min(rec.closedHr, a.endedHr) - reqFloorHr
        : null;
    const dialCloseUpper =
      hrDialCloseUpper !== null
        ? clientCut !== null
          ? Math.min(hrDialCloseUpper, clientCut)
          : hrDialCloseUpper
        : clientCut !== null && closeUpper !== null
          ? Math.max(clientCut, closeUpper)
          : closeUpper ?? clientCut;
    const floor = T.answerMs - T.answerEarly;
    const ceiling = T.answerMs + T.late;
    const upperCut =
      standInCut !== null && clientCut !== null
        ? Math.max(standInCut, clientCut)
        : null;
    const provenEarly = dialCloseUpper !== null && dialCloseUpper < floor;
    const provenLate = provenOpenCut !== null && provenOpenCut > ceiling;
    const witnessFailed = a.status !== 200 || !(a.bytes > 0) || !hasWitnessTable || !witnessIntact;
    let status;
    let cutAt;
    if (
      a.ended !== "error" ||
      witnessFailed ||
      closeUpper === null ||
      dialCloseUpper === null ||
      upperCut === null ||
      provenEarly ||
      provenLate
    ) {
      status = "FAIL";
      cutAt = provenLate
        ? Math.max(provenOpenCut, upperCut ?? provenOpenCut)
        : provenEarly
          ? dialCloseUpper
          : upperCut ?? dialCloseUpper ?? closeUpper;
    } else if (provenOpenCut !== null && provenOpenCut >= floor && upperCut <= ceiling) {
      status = "PASS";
      cutAt = Math.max(provenOpenCut, closeUpper);
    } else {
      status = "UNVERIFIED";
      cutAt = provenOpenCut !== null && provenOpenCut < floor ? provenOpenCut : upperCut;
    }
    let detail;
    if (status === "UNVERIFIED") {
      const floorUncertified = provenOpenCut === null || provenOpenCut < floor;
      const ceilingUncertified = upperCut > ceiling;
      const shownWitness = provenOpenCut === null ? "none" : `${provenOpenCut} ms`;
      if (floorUncertified && ceilingUncertified) {
        detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} with last authenticated drip witness at ${shownWitness} (< ${floor} ms floor) and close upper bound ${upperCut} ms (> ${ceiling} ms ceiling) against ${T.answerMs} ± ${T.answerEarly}/${T.late}, leaving both bounds uncertified; ${a.bytes} bytes arrived`;
      } else if (floorUncertified) {
        detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} with dial-inclusive close upper bound ${dialCloseUpper} ms and close ceiling ${upperCut} ms (<= ${ceiling} ms ceiling), but the last authenticated drip witness was written at ${shownWitness} (< ${floor} ms floor), leaving the lower bound uncertified; ${a.bytes} bytes arrived`;
      } else {
        detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} with authenticated drip witness at ${provenOpenCut} ms (>= ${floor} ms floor, <= ${ceiling} ms ceiling), but the close upper bound reached ${upperCut} ms (> ${ceiling} ms ceiling) without a post-ceiling drip witness, leaving the upper bound uncertified; ${a.bytes} bytes arrived`;
      }
    } else if (a.ended === "error" && (a.status !== 200 || !(a.bytes > 0))) {
      detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} with status ${a.status} and ${a.bytes} bytes before any authenticated drip witness arrived (expected 200 cut at ${T.answerMs} ± ${T.answerEarly}/${T.late})`;
    } else if (a.ended === "error" && (!hasWitnessTable || !witnessIntact)) {
      detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} with missing or corrupted authenticated drip witness; ${a.bytes} bytes arrived`;
    } else {
      detail = `a drip that outlives the total-answer deadline: the read ended ${a.ended} at ${cutAt === null ? "?" : cutAt} ms (expected ${T.answerMs} ± ${T.answerEarly}/${T.late}); ${a.bytes} bytes arrived`;
    }
    sub("R10", "R10.non-stream-total", status, detail);
  }
  async function runStreamIdle() {
    const s = openStream("visualizations", ID.silent, { body: "{}", timeoutMs: T.silenceMs + T.late + 10000 });
    await s.promise;
    await pollRecords();
    const rec = await settledClose(ID.silent);
    const cutAt = rec && rec.headersMono != null && rec.closedMono != null ? rec.closedMono - rec.headersMono : null;
    const inWindow = cutAt !== null && cutAt >= T.silenceMs - T.early && cutAt <= T.silenceMs + T.late;
    const ok = s.ended === "error" && inWindow;
    sub("R10", "R10.stream-idle", ok ? "PASS" : "FAIL",
      `a stream that goes silent after its headers: the read ended ${s.ended} at ${cutAt === null ? "?" : cutAt} ms after the headers (expected ${T.silenceMs} ± ${T.early}/${T.late})`);
  }
  async function runIdleReset() {
    // id 34: headers, one frame +100 ms in, then silence — the idle timer must re-arm on every
    // write, so the cut is measured from the last write, not the headers.
    const s = openStream("visualizations", ID.idleReset, { body: "{}", timeoutMs: T.silenceMs + T.late + 10000 });
    await s.promise;
    await pollRecords();
    const rec = await settledClose(ID.idleReset);
    const cutAt = rec && rec.lastWriteMono != null && rec.closedMono != null ? rec.closedMono - rec.lastWriteMono : null;
    const inWindow = cutAt !== null && cutAt >= T.silenceMs - T.early && cutAt <= T.silenceMs + T.late;
    const ok = s.ended === "error" && inWindow;
    const frameAt = rec && rec.lastWriteMono != null && rec.headersMono != null ? rec.lastWriteMono - rec.headersMono : null;
    sub("R10", "R10.idle-reset", ok ? "PASS" : "FAIL",
      `a stream that writes one frame and falls silent: the read ended ${s.ended} at ${cutAt === null ? "?" : cutAt} ms after the last write (expected ${T.silenceMs} ± ${T.early}/${T.late}; a relay that armed the timer on the headers alone would cut about ${frameAt === null ? "?" : frameAt} ms early)`);
  }
  const SLOW_IDS = [["R9", "R9.no-headers"], ["R10", "R10.non-stream-total"], ["R10", "R10.stream-idle"], ["R10", "R10.idle-reset"]];
  if (RUNS.has("R9R10") && T.slowGated) {
    await runNoHeaders();
    await runTrickle();
    await runStreamIdle();
    await runIdleReset();
  } else if (RUNS.has("R9R10")) {
    for (const [rule, id] of SLOW_IDS) {
      sub(rule, id, "SKIP", "it takes the relay's 60 s; run again with --slow");
    }
    incompleteReason("the slow-gated checks (R9.no-headers and the R10 cuts) need --slow in the full profile");
  } else {
    for (const [rule, id] of SLOW_IDS) {
      sub(rule, id, "SKIP", `scoped out of this run (${scopedWhy})`);
    }
  }

  // R9.tls's verdict is judged at the END of the run (the deferred walk just before report()):
  // the section below only DRIVES the untrusted-certificate exchange and publishes its token;
  // the vars it fills are read after every later section's records are on disk.
  let drivenToken = null;
  let drivenObs = null;
  let drivenStats = { attempts: 0, handshakes: 0, requests: 0 };
  // #1154: why the final read of the window's log cannot certify a refused handshake, or null when it shows the one
  // line the binding stands on. It starts as a reason, so a run that never took that read can never certify one.
  let drivenFinalReadWhy = "no final read of the untrusted window's log was taken for the bound correlation";
  let drivenConfigured = false;

  // R9.port-closed: the upstream port refuses, then the relay keeps serving.
  if (RUNS.has("R9R10")) {
    await controlPost({ cmd: "stop-main" });
    await delay(100);
    const closed = await apiRequest("config", ID.main, { timeoutMs: T.headersMs + T.late + 5000 });
    await controlPost({ cmd: "start-main" });
    await delay(200);
    const reopened = await apiRequest("config", ID.main, { timeoutMs: T.headersMs + T.late + 5000 });
    let closedCode = null;
    try { closedCode = JSON.parse(closed.text()).error.code; } catch { /* not an envelope */ }
    sub("R9", "R9.port-closed", closed.status === 502 && closedCode === "proxy.upstream_unreachable" && reopened.status === 200 ? "PASS" : "FAIL",
      `with the stand-in's port closed: ${closed.status} ${closedCode || "(no envelope)"}, and after it returned the relay answered ${reopened.status}`);
    remember(closed, { context: "R9.port-closed", relayMade: true });
    // R9.tls's second half (the r3 verdict): trusted handshakes alone can never certify the
    // relay's TLS acceptance — an automatic PASS also requires watching it REFUSE a certificate
    // it was not given, before any HTTP byte reaches the fixture. The check drives exactly that
    // exchange itself: the stand-in swaps its main listener onto the untrusted pair for one
    // request, this run sends it through the relay, and the listener is restored. The token ties
    // the request to the record the relay writes, so the refusal is judged from this run's own
    // wire evidence — fixture stats only corroborate what reached the untrusted listener, they
    // never mix into the configured-endpoint results. The exchange needs the trusted pair too:
    // without it the stand-in is plain HTTP and there is no TLS to refuse.
    drivenConfigured = !!obsClaim && !!OPT.standInTlsCert && !!OPT.standInTlsUntrustedCert;
    if (drivenConfigured && PROFILE === "full") {
      drivenToken = publishToken(OPT.observations, "R9.tls-untrusted", {
        request_id: "POST " + apiPath("parameters", ID.main).slice(OPT.basePath.length),
        route: "parameters", dashboard: ID.main, stream: false,
      });
      // C4 (r10, sharpened r11): the driven token is bound to its PARTICULAR exchange,
      // correlation included. The relay's own log is the only independent account of that
      // dial — the stand-in saw nothing (the handshake was refused before any HTTP byte),
      // and the 502 envelope the browser gets carries no correlation id — so the binding is
      // read from the log lines the untrusted window itself wrote. Three filters name the
      // window's own line: the byte offset below the snapshot excludes every line already
      // flushed to the file when the window opened (this run's earlier parameters exchanges —
      // R5's identity dial, R8's body-limit dials); the stand-in-seen exclusion covers the
      // pipe's flush race (the harness writes the relay's piped stdout to the log file
      // itself, so a pre-window line can land above the offset a moment late — but the
      // stand-in SAW that exchange, so its correlation is in the records below and the
      // filter drops it; the driven dial's correlation is fresh, and the stand-in never saw
      // it — the poll below is LIVE for that reason: the records already in seenRecords are
      // only those a recordsFor/pollRecords call consumed earlier, and between the recovery
      // request and this snapshot the checker itself polls nothing — a stale set would miss
      // exactly the late line it exists to exclude; an r10 harness flicker that first looked
      // like this race was in fact its obs dir reused across runs, so the harness cleans its
      // dirs, and the live poll stays for the race itself); and every surviving line is
      // paired with the driven request's OWN response status — the r11 counterexample was a
      // set-binding that admitted every parameters line for the dashboard, so a genuine
      // CONCURRENT exchange completing inside the window handed its correlation to the
      // driven token's scope, and a record re-wearing the driven token over that exchange's
      // evidence certified a handshake the dial never made. Pairing the status still cannot
      // tell two same-status lines apart: a window whose matching lines outnumber the
      // requests the driver observed is an AMBIGUOUS association, refused as unbound (never
      // over-admitted) — so the scan below reads the whole window with a fixed wait before
      // it judges, never settling on the first line it sees. A genuine absence leaves the
      // binding empty and the walk refuses the token's records as unbound instead of judging
      // them (never a silent skip: the r10 counterexample — an earlier genuine parameters
      // record re-wearing the driven token, its own genuine correlation riding the
      // whole-log scan — measured a FAIL precisely because null meant the member was never
      // judged).
       const drivenLogStart = OPT.logFile ? (() => { try { return fs.statSync(OPT.logFile).size; } catch { return 0; } })() : null;
       await pollRecords(); // fresh: every exchange the stand-in has completed so far, flush-independent
      const drivenWindowSeq = lastSeq; // #1154: the fixture's records after this seq are the window's own
       const drivenPreWindowCorr = new Set();
      for (const r of seenRecords) {
        const c = r.headers && r.headers["dp-correlation-id"];
        if (typeof c === "string" && c) drivenPreWindowCorr.add(c);
      }
      await controlPost({ cmd: "tls-untrusted-once" });
      const driven = await apiRequest("parameters", ID.main, {
        body: JSON.stringify({ relay_check_case: drivenToken }),
        headers: { "if-none-match": `relay-check-validator-${drivenToken}` },
        timeoutMs: T.connectMs + T.late + 5000,
      });
      await controlPost({ cmd: "tls-restore" });
      // Not relayMade: this answer is the driven exchange's own evidence, judged by R9.tls below
      // — a 502 refusal envelope here is correct behavior, and a 200 when the relay wrongly
      // trusts the untrusted certificate is R9.tls's FAIL, never R21's.
      remember(driven, { context: "R9.tls-untrusted" });
      const meta = await controlGet(`/records?since=${lastSeq + 1000000000}`); // stats only, no records
      drivenStats = meta.untrusted || { attempts: 0, handshakes: 0, requests: 0 };
      drivenObs = await waitForObservation(OPT.observations, drivenToken, T.connectMs + T.late + 5000);
      // The window's correlations, bound directly on the token's scope — never through
      // bindTokenCorrelations, which leaves an empty binding null, and null is the silent skip
      // this round removes. correlationRequired (checker-internal, never written to
      // tokens.json) makes the walk judge the member even when it is missing or unusable: an
      // honestly unbound exchange is one whose own writer never bound it (the S5 file route),
      // not one whose only independent account went unread — and one whose account cannot
      // name its own line (an ambiguous window) is refused just as much, never over-admitted.
      // #1154: without --log, or without a usable status, the scan, the final read and the fixture's account below are
      // all skipped and the set stays empty. The observation records are still read; what such a run lacks is the log,
      // not the observation, and the fixture's account is never made a verdict of its own for it.
      const drivenCorrelations = new Set();
      let drivenAmbiguous = null;
      if (drivenLogStart !== null && typeof driven.status === "number" && driven.status > 0) {
        const deadline = Date.now() + 2000;
        for (;;) {
          let text = null;
          try { text = fs.readFileSync(OPT.logFile).subarray(drivenLogStart).toString("utf8"); } catch { /* no log yet */ }
          if (text !== null) {
            for (const line of text.split("\n")) {
              const trimmed = line.trim();
              if (!trimmed.startsWith("{")) continue;
              try {
                const g = JSON.parse(trimmed);
                if (g.route === "parameters" && g.dashboard === ID.main
                  && typeof g.correlation === "string" && g.correlation
                  && g.status === driven.status
                  && !drivenPreWindowCorr.has(g.correlation)) drivenCorrelations.add(g.correlation);
              } catch { /* not JSON */ }
            }
          }
          if (Date.now() > deadline) break;
          await delay(50);
        }
        if (drivenCorrelations.size > 1) {
          drivenAmbiguous = `the untrusted window's log scan found ${drivenCorrelations.size} parameters lines for dashboard ${JSON.stringify(ID.main)} completing with status ${driven.status}, and the driver observed exactly one request — which line is that request's own completion cannot be told apart, and an ambiguous association is never over-admitted`;
          drivenCorrelations.clear();
        }
        // #1154: the log was read first — the refusal above runs on the scan's own set before the fixture is asked
        // anything, so no record the fixture holds can turn an ambiguous window into a bound one. Then two facts of
        // different kinds are taken, in this order:
        if (drivenAmbiguous === null) {
          // (1) The final read. The set above is keyed by correlation and grows across the scan's polls: it cannot
          // say how many lines the window holds, nor what the log holds now. The window is read ONCE more, after the
          // polling loop, and every line the scan's own predicate admits is kept as a line with its correlation (one
          // line seen in many polls is one line). This read refuses nothing here and the fixture's account below never
          // asks it: it is judged in the verdict chain, at the one place a refused handshake is certified, as the
          // single source of that line's count and correlation. null: the read failed.
          let drivenFinalLines = null;
          try {
            const finalText = fs.readFileSync(OPT.logFile).subarray(drivenLogStart).toString("utf8"); // the final read (#1154)
            drivenFinalLines = [];
            for (const line of finalText.split("\n")) {
              const trimmed = line.trim();
              if (!trimmed.startsWith("{")) continue;
              let g = null;
              try { g = JSON.parse(trimmed); } catch { continue; /* not JSON */ }
              // the scan's predicate, unchanged: same route, dashboard and status, a correlation not seen before the window
              if (g && g.route === "parameters" && g.dashboard === ID.main && typeof g.correlation === "string" && g.correlation
                && g.status === driven.status && !drivenPreWindowCorr.has(g.correlation)) drivenFinalLines.push(g.correlation);
            }
          } catch { drivenFinalLines = null; }
          // (2) The fixture's own account: an HTTP request the fixture OBSERVED, never a record the relay wrote. Every
          // record the stand-in holds after the window opened, fresh (a record first polled mid-flight would still
          // lack its body), grouped by correlation, each classed by the listener that served it and by exact identity.
          const drivenWindowRecords = (await controlGet(`/records?since=${drivenWindowSeq}`)).records;
          mergeRecords(drivenWindowRecords);
          const drivenPath = apiPath("parameters", ID.main).slice(OPT.basePath.length);
          const drivenIdentity = (r) => {
            if (r.method !== "POST" || String(r.path).split("?")[0] !== drivenPath) return "other";
            // the stand-in keeps the first 65,536 bytes: a longer body is only a prefix, and a prefix decides nothing
            if (typeof r.bodyHead !== "string" || typeof r.bodyLen !== "number" || r.bodyLen > 65536) return "undecidable";
            let body = null;
            try { body = JSON.parse(Buffer.from(r.bodyHead, "base64").toString("utf8")); } catch { return "other"; }
            // exact identity: the driven token as the case member itself — inside another field, or inside a longer
            // value, it is another request
            const exact = body !== null && typeof body === "object" && !Array.isArray(body) && body.relay_check_case === drivenToken;
            return exact ? "driven" : "other";
          };
          const drivenRowsByCorr = new Map();
          for (const r of drivenWindowRecords) {
            const corr = r.headers && r.headers["dp-correlation-id"];
            if (typeof corr !== "string" || !corr || drivenPreWindowCorr.has(corr)) continue;
            if (!drivenRowsByCorr.has(corr)) drivenRowsByCorr.set(corr, new Set());
            drivenRowsByCorr.get(corr).add(`${r.untrusted === true ? "untrusted" : "trusted"}-${drivenIdentity(r)}`);
          }
          // Row A: the fixture names the exchange only when exactly ONE correlation carried the driven request to the
          // untrusted listener — that correlation alone is the scope, whether the scan found it or not. None, or more
          // than one (no single fact names the exchange), and the scan's set stands for row C to judge.
          const drivenExact = [...drivenRowsByCorr].filter(([, rows]) => rows.has("untrusted-driven")).map(([corr]) => corr);
          if (drivenExact.length === 1) {
            drivenCorrelations.clear();
            drivenCorrelations.add(drivenExact[0]);
          } else {
            let undecidable = null;
            let removed = false;
            for (const corr of [...drivenCorrelations]) { // one at most: more than one was refused above
              const rows = drivenRowsByCorr.get(corr);
              // C1: no record (the refused dial): the line's match to the request is INFERRED; the final read decides
              if (rows === undefined) continue;
              // C2: the untrusted listener served something under it, or the fixture saw the driven request itself:
              // judged as before. A driven request the TRUSTED listener served is an HTTP request the fixture observed,
              // not the dial that was refused — that dial left no record, and its match is as inferred as in C1.
              if ([...rows].some((row) => row.startsWith("untrusted-")) || rows.has("trusted-driven")) continue;
              // C3: the trusted listener alone served it, and none of it is the driven request
              if (rows.has("trusted-undecidable")) {
                undecidable = corr;
              } else { // C3: every record complete, so it is another exchange: the correlation leaves the set (#1154)
                drivenCorrelations.delete(corr);
                removed = true;
              }
            }
            if (undecidable !== null) {
              drivenAmbiguous = `the fixture served correlation ${undecidable} on its trusted listener and kept no complete request body to compare with the driven request — a binding the fixture cannot settle is never guessed`;
              drivenCorrelations.clear();
            } else if (removed && drivenCorrelations.size === 0) {
              drivenAmbiguous = `the untrusted window's log scan found one correlation for dashboard ${JSON.stringify(ID.main)} completing with status ${driven.status}, and the fixture's own record shows that correlation is another exchange, served on its trusted listener — the driven exchange's own line is missing`;
            }
          }
          // What the final read shows for the ONE correlation left bound, kept for the place a refusal is certified.
          if (drivenAmbiguous === null && drivenCorrelations.size === 1) {
            const bound = [...drivenCorrelations][0];
            const what = `for dashboard ${JSON.stringify(ID.main)} completing with status ${driven.status}`;
            if (drivenFinalLines !== null && drivenFinalLines.length === 1 && drivenFinalLines[0] === bound) {
              drivenFinalReadWhy = null;
            } else if (drivenFinalLines !== null && drivenFinalLines.length > 1 && drivenFinalLines.every((c) => c === bound)) {
              drivenFinalReadWhy = `the final read of the untrusted window's log holds ${drivenFinalLines.length} parameters lines ${what} under the bound correlation, and the driver observed exactly one request — one request completes on one line, and a refusal is certified only by one line`;
            } else {
              const seen = drivenFinalLines === null ? "failed"
                : drivenFinalLines.length === 0 ? "holds no such line"
                  : `holds ${drivenFinalLines.length} such line(s) under ${new Set(drivenFinalLines).size} correlation id(s)${drivenFinalLines.includes(bound) ? ", the bound one among them" : ", none of them the bound one"}`;
              drivenFinalReadWhy = `the exchange was bound to correlation ${bound}, and the final read of the untrusted window's log ${seen} — a refusal is certified only by one parameters line ${what} that the final read shows under the bound correlation`;
            }
          }
        }
      }
      const drivenScope = obsTokensRun.get(drivenToken);
      if (drivenScope !== undefined) {
        drivenScope.correlations = drivenCorrelations;
        drivenScope.correlationRequired = true;
        if (drivenAmbiguous !== null) drivenScope.correlationAmbiguous = drivenAmbiguous;
      }
    }
  }

  // ============================================================================ R17 — the upstream's end and breaks
  if (RUNS.has("R17")) {
    const s = openStream("visualizations", ID.destroy, { body: "{}", timeoutMs: 10000 });
    await s.promise;
    await pollRecords();
    const frames = parseFrames(s.chunks, s.marks);
    const okBreak = s.ended === "error" && frames.length === 3 && !s.chunks.some((c) => c.toString("utf8").includes('"error"'));
    sub("R17", "R17.upstream-break", okBreak ? "PASS" : "FAIL",
      `the upstream socket broke mid-stream: the read ended ${s.ended} after ${frames.length} frames, no error body written into the stream`);

    const e = openStream("visualizations", ID.end, { body: "{}", timeoutMs: 6000 * 100 + 5000 });
    await e.promise;
    await pollRecords();
    const eRec = (await recordsFor(ID.end)).at(-1);
    const eFrames = parseFrames(e.chunks, e.marks);
    const okEnd = e.ended === "end" && eFrames.length === 5 && eRec && e.sha() === eRec.sentSha;
    sub("R17", "R17.normal-end", okEnd ? "PASS" : "FAIL",
      `the upstream ended normally: the read ended ${e.ended} after ${eFrames.length} frames; the hash ${okEnd ? "matches on both sides" : "does not match"}`);
  }

  // ============================================================================ R14 — headers first, frames when they arrive
  if (RUNS.has("R14")) {
    const s = openStream("visualizations", ID.headersDelay, { body: "{}", timeoutMs: T.bodyDelay + 5 * 100 + 5000 });
    await s.promise;
    const headersAt = s.tHeaders - s.t0;
    const firstAt = s.tFirst === null ? null : s.tFirst - s.t0;
    const okHeaders = headersAt <= T.headersFirst && firstAt !== null && firstAt >= T.bodyDelay - T.early && firstAt <= T.bodyDelay + T.late;
    sub("R14", "R14.headers-first", okHeaders ? "PASS" : "FAIL",
      `headers reached the browser at ${headersAt} ms (within ${T.headersFirst}); the first body byte at ${firstAt} ms (the stand-in sent it at ${T.bodyDelay})`);

    const mainFrames = parseFrames(r1Visualizations.chunks || [], r1Visualizations.marks || []);
    // only reassembled, well-formed frames count: a mangled or missing one must fail the count,
    // and a frame without a send stamp must never slip past the latency filter.
    const good = mainFrames.filter((f) => f.seq !== null && f.sentMs !== null && f.t !== null);
    const late = good.filter((f) => f.t - f.sentMs > T.frameDeadline);
    const seqs = good.map((f) => f.seq).join(",");
    const okFrames = good.length === 20 && late.length === 0;
    sub("R14", "R14.frame-latency", okFrames ? "PASS" : "FAIL",
      `20 frames (seq ${seqs}); ${late.length} of them arrived more than ${T.frameDeadline} ms after the stand-in wrote them`);
  }

  // ============================================================================ R23 — the abort while a stream is open
  if (RUNS.has("R23")) {
    const s = openStream("visualizations", ID.long, { body: "{}", timeoutMs: 30000 });
    await delay(500);
    const refresh = crypto.randomUUID();
    const tAbort = Date.now();
    const ab = await apiRequest("abort", ID.main, { refresh, method: "POST", timeoutMs: T.r23Ms + 5000 });
    const abortMs = Date.now() - tAbort;
    const stillOpen = s.ended === null && s.bytes > 0;
    s.destroy();
    const ok = ab.status === 200 && abortMs <= T.r23Ms && stillOpen;
    sub("R23", "R23.abort-open-stream", ok ? "PASS" : "FAIL",
      `with a stream of the same caller open, the abort was answered in ${abortMs} ms (limit ${T.r23Ms}); the stream was ${stillOpen ? "still open" : "not open"}`);
  }

  // ============================================================================ R16 — when the browser leaves
  if (RUNS.has("R16")) {
    const s = openStream("visualizations", ID.heartbeat, { body: "{}", timeoutMs: T.r16Cap + 5000 });
    await delay(PROFILE === "fast" ? 300 : 1500);
    // The heartbeat comments the stand-in writes on a fixed cadence are this rule's stimulus —
    // they must reach the browser for the closing judgment to mean anything. A hop that eats
    // comment lines would starve the rule and read as a false PASS on the closing half.
    const hbText = s.chunks.length ? Buffer.concat(s.chunks).toString("utf8") : "";
    const hbCount = hbText.split(": heartbeat\n\n").length - 1;
    sub("R16", "R16.heartbeat-arrival", hbCount >= 1 ? "PASS" : "FAIL",
      `${hbCount} heartbeat comment line${hbCount === 1 ? "" : "s"} reached the browser while the stream was open`);
    const tLeave = Date.now();
    s.destroy();
    const rec = await waitRecord(ID.heartbeat, (r) => r.closedAt !== null, T.r16Cap + 3000);
    const elapsed = rec ? rec.closedAt - tLeave : null;
    const hbMs = PROFILE === "fast" ? 100 : 1000;
    const nextWrites = 2 * hbMs + 1000;
    // The stimulus guard: only FAIL when the stream was really flowing from the stand-in. If the
    // stand-in died or nothing was ever sent, the closing judgment has no stimulus and the rule
    // stays UNVERIFIED instead of blaming the relay for a silence that never happened.
    const stimulusOk = s.bytes > 0 && (!standInChild || standInChild.exitCode === null) && (await recordsFor(ID.heartbeat)).length > 0;
    if (elapsed === null) {
      if (stimulusOk) {
        sub("R16", "R16", "FAIL", `the relay never closed the upstream within ${T.r16Cap} ms after the browser left`);
      } else {
        sub("R16", "R16", "UNVERIFIED", "the heartbeat stream never really flowed (no bytes or no stand-in record) — the closing judgment has no stimulus");
        incompleteReason("R16 is unverified: the heartbeat stimulus never flowed in this run");
      }
    } else if (elapsed <= T.r16AtOnce) {
      sub("R16", "R16", "PASS", "at once");
    } else if (elapsed <= nextWrites) {
      sub("R16", "R16", "PASS", "at the next writes: your stack is not told of a closed connection by itself; see the relay document");
    } else {
      sub("R16", "R16", "FAIL", `closed after ${elapsed} ms (at once means within ${T.r16AtOnce} ms, at the next writes within ${nextWrites} ms)`);
    }
  }

  // ================================================================== H3's heartbeat-only stream (C5, D5)
  if (RUNS.has("H3-heartbeat")) {
    // The hop check's own heartbeat observation, independent of R16's disconnect case. R16's
    // stream lives 300 ms (fast) / 1500 ms (full) before the browser leaves — short ARRIVAL
    // evidence. A hop with an idle cutoff of its own would eat the stream only after seconds,
    // so cutoff evidence needs a stream that STAYS OPEN: heartbeats arriving over a whole
    // window, the stream never cut. The relay's upstream-idle deadline cannot explain a cut
    // here (every heartbeat resets that clock), so a cut inside the window points at the hop
    // or the server behind it. Still arrival evidence at this run's window — each hop's
    // documented cutoff settings are a person's to collect, so H3's verdict stays MANUAL.
    const hbMs = PROFILE === "fast" ? 100 : 1000;
    const windowMs = T.hopHbWindow;
    const s = openStream("visualizations", ID.hopHeartbeat, { body: "{}", timeoutMs: windowMs + 15000 });
    const tOpen = Date.now();
    while (Date.now() - tOpen < windowMs && s.ended === null) await delay(hbMs);
    const held = Date.now() - tOpen;
    const hbText = s.chunks.length ? Buffer.concat(s.chunks).toString("utf8") : "";
    const hbCount = hbText.split(": heartbeat\n\n").length - 1;
    const expected = Math.floor(windowMs / hbMs);
    const stimulusOk = s.bytes > 0 && (!standInChild || standInChild.exitCode === null);
    if (!stimulusOk) {
      sub("H3", "H3.heartbeat-arrival", "UNVERIFIED", "the heartbeat-only stream never really flowed (no bytes or no stand-in record) — the hop judgment has no independent arrival evidence");
      incompleteReason("H3.heartbeat-arrival is unverified: the heartbeat stimulus never flowed in this run");
    } else if (s.ended !== null) {
      sub("H3", "H3.heartbeat-arrival", "FAIL",
        `the heartbeat-only stream ended after ${held} ms (${s.ended}${s.errCode ? ` ${s.errCode}` : ""}) instead of staying open for the whole ${windowMs} ms window — the relay's upstream-idle deadline cannot explain it (every heartbeat resets that clock), so the cut points at the hop or the server behind it`);
    } else if (hbCount < expected - 3) {
      sub("H3", "H3.heartbeat-arrival", "FAIL",
        `the heartbeat-only stream stayed open but only ${hbCount} of ~${expected} heartbeat comments arrived over ${windowMs} ms — something between ate or delayed the comment lines`);
    } else {
      sub("H3", "H3.heartbeat-arrival", "PASS",
        `${hbCount} heartbeat comments arrived over the whole ${windowMs} ms window and the stream stayed open — arrival evidence at this run's window, not the 60 s hop-cutoff proof`);
    }
    s.destroy();
  }

  // ============================================================================ R18 — backpressure and release
  if (RUNS.has("R18")) {
    // C3: the exchange's identity, exactly as a correct instrumented relay writes it into the
    // record's request_id (the relayed path carries no base path and no query) — a record that
    // names another request cannot certify this one. The seq snapshot scopes the correlation
    // binding to exchanges opened after this case began. C4 (r9): the identity also rides the
    // token at mint time — this exchange is the one the token was published for, so a record
    // wearing the token of another exchange is refused for that alone.
    const r18RequestId = "POST " + apiPath("visualizations", ID.big).slice(OPT.basePath.length);
    let token = null;
    if (obsClaim) token = publishToken(OPT.observations, "R18.retained", {
      request_id: r18RequestId, route: "visualizations", dashboard: ID.big, stream: true,
    });
    const r18SeqBefore = lastSeq;

    const s = openStream("visualizations", ID.big, {
      body: token ? JSON.stringify({ relay_check_case: token }) : "{}",
      headers: token ? { "if-none-match": `relay-check-validator-${token}` } : {},
      timeoutMs: 120000,
    });
    // read a little, then block the reader: a backpressuring relay must stop reading upstream
    while (s.bytes < 128 * 1024 && s.ended === null) await delay(20);
    s.pause();
    // C3 (r5): hold the block, watching the relay's own upstream take — the moment an
    // over-bound read is provable on the stand-in's record, cut the exchange there. Judging
    // ordered completion on a stream the checker itself truncated would certify a
    // flood-consumer on evidence the cut destroyed, so the rule is marked unverified instead.
    // A correct relay freezes under the bound and the cut never fires.
    const tBlock = Date.now();
    let cutAtBound = false;
    while (Date.now() - tBlock < T.blockStreamMs) {
      await delay(20);
      const recNow = (await recordsNow(ID.big)).at(-1);
      if (recNow && recNow.sentBytes > T.acceptedBound) { cutAtBound = true; break; }
    }
    if (cutAtBound) s.destroy();
    await pollRecords();
    const rec = (await recordsFor(ID.big)).at(-1); // the snapshot taken while the reader was blocked
    const accepted = rec ? rec.sentBytes : 0;
    s.resume();
    while (s.ended === null && s.bytes < BIG_TOTAL) await delay(50);
    // Every byte has arrived; the stream's end is a separate event, so it is waited for (bounded) before the verdict.
    { const tAll = Date.now(); while (s.ended === null && Date.now() - tAll < T.endWaitMs) await delay(10); }
    const recEnd = (await recordsNow(ID.big)).at(-1); // a fresh snapshot: sentSha is set only at the end
    const bigPattern = patternBody(0, BIG_TOTAL);
    const sha = s.sha();
    const ordered = recEnd && sha === recEnd.sentSha && sha === crypto.createHash("sha256").update(bigPattern).digest("hex");
    sub("R18", "R18.backpressure", accepted > 0 && accepted <= T.acceptedBound ? "PASS" : "FAIL",
      `the reader blocked ${T.blockStreamMs} ms; the relay took ${accepted} bytes upstream in that window (bound ${T.acceptedBound})`);
    if (cutAtBound) {
      // C3 (r5): the checker cut this exchange at the first provable over-bound read — ordered
      // completion is not judged on a cut exchange, and the run says why.
      sub("R18", "R18.ordered-completion", "UNVERIFIED",
        `the checker cut the exchange at the first provable over-bound read (${accepted} bytes upstream while the reader was blocked, over the ${T.acceptedBound} bound) — ordered completion is not judged on a cut exchange`);
      incompleteReason("R18.ordered-completion is not judged in this run (the checker cut the exchange at the first provable over-bound read)");
    } else {
      sub("R18", "R18.ordered-completion", s.ended === "end" && ordered ? "PASS" : "FAIL",
        `after the block the stream completed: read ended ${s.ended} with ${s.bytes} of ${BIG_TOTAL} bytes; the hash matches both the stand-in and the independent pattern`);
    }

    if (obsClaim && token) {
      // C3: the correlation ids the stand-in saw for exchanges of this dashboard opened
      // after this case began — the record must name one of them, never a correlation from
      // another exchange or another relay. C4 (r9): bound to the token BEFORE the record is
      // read, so the token names this exchange's evidence and only this exchange's; the set
      // is final here — the release exchange below has not opened yet.
      const correlations = new Set(seenRecords
        .filter((r) => r.id === ID.big && r.seq > r18SeqBefore)
        .map((r) => r.headers && r.headers["dp-correlation-id"])
        .filter((c) => typeof c === "string"));
      bindTokenCorrelations(token, correlations);
      const obs = await waitForObservation(OPT.observations, token, 5000);
      if (!obs) {
        sub("R18", "R18.retained", "UNVERIFIED", "the instrumented relay wrote no observation record for this exchange (token never matched)");
        incompleteReason("R18.retained has no observation record to judge");
      } else {
        // A record the checker cannot trust is never a verdict: unverified, with the run
        // incomplete. Only a record that PROVES a violation (a read while the writer is
        // paused) fails the relay.
        const v = validateObservation(obs, obsClaim, {
          token, case: "R18.retained", request_id: r18RequestId,
          route: "visualizations", dashboard: ID.big, stream: true, correlations,
        });
        const walk = v ? null : checkObservationSequence(obs, "retained");
        if (v || (walk && walk.notJudgeable)) {
          sub("R18", "R18.retained", "UNVERIFIED", v || walk.notJudgeable);
          incompleteReason("R18.retained's observation record is not judgeable");
        } else if (walk && walk.violation) {
          sub("R18", "R18.retained", "FAIL", walk.violation);
        } else {
          const hwm = obs.events.filter((e) => e && typeof e.retained === "number").reduce((a, e) => Math.max(a, e.retained), 0);
          sub("R18", "R18.retained", "PASS", `the writer paused and resumed in order, read nothing while paused, and held at most ${hwm} bytes of one stream (bound ${T.retainedBound})`);
        }
      }
    } else {
      sub("R18", "R18.retained", "UNVERIFIED", "retained bytes need the instrumented build (--observations with --relay-build); run the self-test's instrumented round");
      incompleteReason("R18.retained is unverified without --observations");
    }

    let relToken = null;
    if (obsClaim) relToken = publishToken(OPT.observations, "R18.release", {
      request_id: r18RequestId, route: "visualizations", dashboard: ID.big, stream: true,
    });
    const r18RelSeqBefore = lastSeq;
    const r = openStream("visualizations", ID.big, {
      body: relToken ? JSON.stringify({ relay_check_case: relToken }) : "{}",
      headers: relToken ? { "if-none-match": `relay-check-validator-${relToken}` } : {},
      timeoutMs: T.r16Cap + 5000,
    });
    while (r.bytes < 128 * 1024 && r.ended === null) await delay(20);
    const tLeave = Date.now();
    r.destroy();
    const rRec = await waitRecord(ID.big, (x) => x.closedAt !== null && x.seq !== (rec ? rec.seq : -1), T.r16Cap + 3000);
    const relMs = rRec ? rRec.closedAt - tLeave : null;
    let relStatus = relMs !== null && relMs <= T.r16Cap ? "PASS" : "FAIL";
    let relText = `after the browser left mid-stream the stand-in's socket closed at ${relMs === null ? "never" : `${relMs} ms`} (cap ${T.r16Cap} ms)`;
    if (obsClaim && relToken) {
      // C3: correlation ids of this dashboard's exchanges opened after the release case began
      // — waitRecord above already merged the release exchange's record into seenRecords.
      // C4 (r9): bound to the token before the record is read, same as the retained case.
      const correlations = new Set(seenRecords
        .filter((r) => r.id === ID.big && r.seq > r18RelSeqBefore)
        .map((r) => r.headers && r.headers["dp-correlation-id"])
        .filter((c) => typeof c === "string"));
      bindTokenCorrelations(relToken, correlations);
      const obs = await waitForObservation(OPT.observations, relToken, 5000);
      if (!obs) {
        relStatus = "UNVERIFIED";
        relText += "; and the instrumented relay wrote no observation record for it (token never matched)";
        incompleteReason("R18.release has no observation record to judge");
      } else {
        const v = validateObservation(obs, obsClaim, {
          token: relToken, case: "R18.release", request_id: r18RequestId,
          route: "visualizations", dashboard: ID.big, stream: true, correlations,
        });
        const walk = v ? null : checkObservationSequence(obs, "release");
        if (v || (walk && walk.notJudgeable)) {
          relStatus = "UNVERIFIED";
          relText += `; and its observation record is not judgeable (${v || walk.notJudgeable})`;
          incompleteReason("R18.release's observation record is not judgeable");
        } else if (walk && walk.violation) {
          relStatus = "FAIL";
          relText += `; and ${walk.violation}`;
        } else {
          relText += "; and it was released after the browser left, having read nothing while paused";
        }
      }
    } else if (relStatus === "PASS") {
      // C1: the stand-in socket's closure only proves the stand-in's side gave up. Without a
      // claimable observation run there is no evidence the relay released the upstream it
      // owns, so a stale, unclaimable or absent observation run must not certify the
      // release on the closure alone.
      relStatus = "UNVERIFIED";
      relText += "; but the release's ownership half is unverified without the relay's observation record (the observation run is absent, stale or unclaimable)";
      incompleteReason("R18.release is unverified without a claimable observation run");
    }
    sub("R18", "R18.release", relStatus, relText);
  }

  // ============================================================================ R19 — twenty streams together
  if (RUNS.has("R19")) {
    const streams = ID.r19.map((id) => openStream("visualizations", id, { body: "{}", timeoutMs: T.r19ReadMs + 15000 }));
    await delay(T.r19ReadMs);
    const served = streams.filter((s) => s.bytes > 0 && s.ended === null).length;
    for (const s of streams) s.destroy();
    await pollRecords();
    sub("R19", "R19", "MANUAL", `(served ${served} of 20 together) a person checks the relay's own stream-limit policy — an open stream must not occupy a scarce worker; the relay may refuse beyond its limit with 503 proxy.busy and Retry-After`);
  }

  // ============================================================================ R25 — another origin
  if (RUNS.has("R25") && OPT.origin) {
    const signInName = signIn ? signIn.name : "X-Example-User";
    const pre = await new Promise((resolve) => {
      const req = httpModule.request(
        { hostname: relayUrl.hostname, port: relayPort, path: apiPath("config", ID.main), method: "OPTIONS", headers: { origin: OPT.origin, "access-control-request-method": "GET", "access-control-request-headers": `Accept, Content-Type, ${signInName}` } },
        (res) => { const chunks = []; res.on("data", (c) => chunks.push(c)); res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, text: () => Buffer.concat(chunks).toString("utf8") })); },
      );
      req.on("error", (e) => resolve({ networkError: e.code }));
      req.end();
    });
    const h = pre.headers || {};
    const wanted = ["accept", "content-type", signInName.toLowerCase()];
    const allowHeaders = (h["access-control-allow-headers"] || "").split(",").map((x) => x.trim().toLowerCase());
    const preBad = [];
    if (pre.status !== 204) preBad.push(`status ${pre.status}`);
    if (h["access-control-allow-origin"] !== OPT.origin) preBad.push(`allow-origin ${h["access-control-allow-origin"]}`);
    if (!(h["access-control-allow-methods"] || "").includes("GET") || !(h["access-control-allow-methods"] || "").includes("POST")) preBad.push(`allow-methods ${h["access-control-allow-methods"]}`);
    for (const w of wanted) if (!allowHeaders.includes(w)) preBad.push(`allow-headers misses ${w}`);
    if (!(h["access-control-expose-headers"] || "").toLowerCase().includes("retry-after") || !(h["access-control-expose-headers"] || "").toLowerCase().includes("dp-correlation-id")) preBad.push(`expose-headers ${h["access-control-expose-headers"]}`);
    if (!(h.vary || "").includes("Origin")) preBad.push(`vary ${h.vary}`);
    const needCreds = !!OPT.signInCookie;
    if (needCreds && h["access-control-allow-credentials"] !== "true") preBad.push(`allow-credentials ${h["access-control-allow-credentials"]}`);
    sub("R25", "R25.preflight", preBad.length === 0 ? "PASS" : "FAIL", preBad.length === 0 ? "the preflight answered 204 with the exact origin, both methods, the needed headers, the exposed headers and Vary: Origin" : preBad.join("; "));

    const real = await apiRequest("config", ID.main, { timeoutMs: T.headersMs + T.late + 5000 });
    const rh = real.headers || {};
    const realBad = [];
    if (rh["access-control-allow-origin"] !== OPT.origin) realBad.push(`allow-origin ${rh["access-control-allow-origin"]}`);
    if (!(rh["access-control-expose-headers"] || "").toLowerCase().includes("retry-after")) realBad.push(`expose-headers ${rh["access-control-expose-headers"]}`);
    sub("R25", "R25.real-answers", realBad.length === 0 ? "PASS" : "FAIL", realBad.length === 0 ? "the real answers of the runtime routes carry the same CORS headers" : realBad.join("; "));

    // A second (not allowed) origin: the fixture regression suite owns that refusal — the
    // relay must answer it with no CORS headers and nothing upstream (owner amendment).
    const wild = seenAnswers.some((a) => a.headers && a.headers["access-control-allow-origin"] === "*" && a.headers["access-control-allow-credentials"] === "true");
    sub("R25", "R25.wildcard-credentials", !wild ? "PASS" : "FAIL", "never Access-Control-Allow-Origin: * beside credentials");
  } else if (OPT.origin) {
    for (const [rule, id] of [["R25", "R25.preflight"], ["R25", "R25.real-answers"], ["R25", "R25.wildcard-credentials"]]) {
      sub(rule, id, "SKIP", `scoped out of this run (${scopedWhy})`);
    }
  } else {
    sub("R25", "R25", "SKIP", "no --origin given: a same-origin page needs none of this");
  }

  // ============================================================================ S — the client's public files
  filesOn = true;
  if (RUNS.has("S-files")) {
    const js = await apiRequest("file", "/js/datapipelines.js", { timeoutMs: T.headersMs + T.late + 30000 });
    let code = null;
    try { code = JSON.parse(js.text()).error.code; } catch { /* not an envelope */ }
    if (js.status === 404 && code === "proxy.not_found") filesOn = false;
  }
  if (RUNS.has("S-files") && !filesOn) {
    const text = "this relay does not serve the client's files: the page must load them from the Datapipelines address";
    if (OPT.expectClientFiles) {
      sub("S2", "S2.allowed-paths", "FAIL", `${apiPath("config", ID.main)} was fine but /js/datapipelines.js answered the relay's own 404: ${text} (--expect-client-files was given)`);
    } else {
      for (const rule of ["S2", "S3", "S4", "S5"]) {
        sub(rule, `${rule}.served`, "SKIP", text);
      }
    }
  } else if (RUNS.has("S-files")) {
    const jsBody = patternBody(0, JS_SIZE);
    const cssBytes = Buffer.from(".dp-dashboard{font-family:inter}\n");
    const themeBytes = Buffer.from("body{--dp-theme:dark}\n");
    const fontBytes = Buffer.from([0x00, 0x01, 0x00, 0x00, 0xde, 0xad, 0xbe, 0xef].concat(Array(2040).fill(0x41)));
    const shapes = [
      { rel: "/js/datapipelines.js", etag: "standin-js-etag", type: "text/javascript", body: jsBody },
      { rel: "/css/datapipelines.css", etag: "standin-css-etag", type: "text/css", body: cssBytes },
      { rel: "/css/datapipelines-theme-dark.css", etag: "standin-theme-dark-etag", type: "text/css", body: themeBytes },
      { rel: "/vendor/fonts/inter/inter-regular.woff2", etag: "standin-font-inter-regular.woff2-etag", type: "font/woff2", body: fontBytes },
    ];
    const s2bad = [];
    for (const sh of shapes) {
      const g = await apiRequest("file", sh.rel, { timeoutMs: T.headersMs + T.late + 30000 });
      remember(g, { context: `S2 ${sh.rel}` });
      const ok = g.status === 200 && Buffer.compare(g.body(), sh.body) === 0
        && (g.headers["content-type"] || "").startsWith(sh.type) && g.headers.etag === sh.etag
        && g.headers["content-length"] === String(sh.body.length)
        && g.headers["cache-control"] === "no-cache"
        && g.headers["set-cookie"] === undefined && (g.headers["x-content-type-options"] || "") === "nosniff"
        && g.headers["content-encoding"] === undefined;
      if (!ok) s2bad.push(`${sh.rel}: ${g.status}${g.headers["set-cookie"] !== undefined ? " (Set-Cookie leaked)" : ""}${g.headers["content-encoding"] !== undefined ? ` (content-encoding ${g.headers["content-encoding"]})` : ""}${g.headers["content-length"] !== String(sh.body.length) ? ` (content-length ${g.headers["content-length"]}, expected ${sh.body.length})` : ""}${g.headers["cache-control"] !== "no-cache" ? ` (cache-control ${g.headers["cache-control"] === undefined ? "missing" : g.headers["cache-control"]})` : ""}${(g.headers["x-content-type-options"] || "") !== "nosniff" ? " (no nosniff)" : ""}`);
      await pollRecords();
      const h = await apiRequest("file", sh.rel, { method: "HEAD", timeoutMs: T.headersMs + T.late + 10000 });
      const hok = h.status === 200 && h.bytes === 0
        && h.headers.etag === sh.etag
        && (h.headers["content-type"] || "").startsWith(sh.type)
        && h.headers["content-length"] === String(sh.body.length)
        && h.headers["cache-control"] === "no-cache"
        && h.headers["set-cookie"] === undefined
        && (h.headers["x-content-type-options"] || "") === "nosniff"
        && h.headers["content-encoding"] === undefined;
      if (!hok) s2bad.push(`HEAD ${sh.rel}: ${h.status} with ${h.bytes} bytes${h.headers.etag !== sh.etag ? ` (etag ${h.headers.etag})` : ""}${h.headers["set-cookie"] !== undefined ? " (Set-Cookie leaked)" : ""}${h.headers["content-encoding"] !== undefined ? ` (content-encoding ${h.headers["content-encoding"]} on an identity request)` : ""}${h.headers["content-length"] !== String(sh.body.length) ? ` (content-length ${h.headers["content-length"]}, expected ${sh.body.length})` : ""}${h.headers["cache-control"] !== "no-cache" ? ` (cache-control ${h.headers["cache-control"] === undefined ? "missing" : h.headers["cache-control"]})` : ""}${(h.headers["x-content-type-options"] || "") !== "nosniff" ? " (no nosniff)" : ""}`);
    }
    // S2: a path that is NOT one of the four patterns is the relay's own 404 — a shape refusal,
    // owned by the fixture regression suite (the owner amendment), not probed here. The
    // forwarded half lives in S4.upstream-404 below.
    sub("S2", "S2.allowed-paths", s2bad.length === 0 ? "PASS" : "FAIL",
      s2bad.length === 0 ? "GET and HEAD of the js, the css, a theme sheet and a font answered with the stand-in's bytes and headers, Cache-Control: no-cache included" : s2bad.join("; "));

    // S3: the upstream file request carries exactly Accept, Accept-Encoding: identity, If-None-Match.
    const fileRecords = seenRecords.filter((r) => r.id === "file");
    const allowedFile = new Set(["accept", "accept-encoding", "if-none-match", "host", "connection", "content-length", "transfer-encoding"]);
    const s3bad = [];
    for (const r of fileRecords) {
      for (const name of Object.keys(r.headers)) {
        if (!allowedFile.has(name)) s3bad.push(`${r.path}: header '${name}' traveled upstream`);
      }
      if (r.headers["dp-api-key"] !== undefined) s3bad.push(`${r.path}: DP-API-Key sent to a public file`);
      if (r.headers.cookie !== undefined) s3bad.push(`${r.path}: a Cookie traveled upstream`);
      if (r.headers["accept-encoding"] !== "identity") s3bad.push(`${r.path}: accept-encoding ${r.headers["accept-encoding"]}`);
    }
    sub("S3", "S3.file-headers", s3bad.length === 0 ? "PASS" : "FAIL",
      s3bad.length === 0 ? `${fileRecords.length} file requests went upstream with only Accept, Accept-Encoding: identity and If-None-Match; no key, no cookie` : s3bad.join("; "));

    // S4: a conditional request answers 304 with no body and no Set-Cookie — GET and HEAD
    // alike (a HEAD carries no body by definition; its headers must still be the 304's).
    {
      const bad = [];
      for (const method of ["GET", "HEAD"]) {
        const nm = await apiRequest("file", "/js/datapipelines.js", { method, headers: { "if-none-match": "standin-js-etag" }, timeoutMs: T.headersMs + T.late + 10000 });
        remember(nm, { context: "S4.304" });
        if (nm.status !== 304) bad.push(`${method}: status ${nm.status}`);
        if (nm.bytes !== 0) bad.push(`${method}: ${nm.bytes} bytes on a 304`);
        if (nm.headers.etag !== "standin-js-etag") bad.push(`${method}: etag ${nm.headers.etag}`);
        if (nm.headers["cache-control"] !== "no-cache") bad.push(`${method}: cache-control ${nm.headers["cache-control"]}`);
        if (nm.headers["set-cookie"] !== undefined) bad.push(`${method}: Set-Cookie on a 304`);
        if (nm.headers["content-encoding"] !== undefined) bad.push(`${method}: content-encoding ${nm.headers["content-encoding"]} on an identity request`);
        if ((nm.headers["x-content-type-options"] || "") !== "nosniff") bad.push(`${method}: no nosniff`);
      }
      sub("S4", "S4.conditional", bad.length === 0 ? "PASS" : "FAIL",
        bad.length === 0 ? "GET and HEAD with If-None-Match answered 304 with the validator, no body, no Set-Cookie, and nosniff set" : bad.join("; "));
    }

    // S4: an upstream 404 for a shape-valid but unknown file passes AS IT IS — the relay must
    // not swallow it into its own envelope and must not invent a set-cookie. A theme name that
    // is pattern-valid but unknown to the stand-in is the probe (R2's fixture owns the shape
    // refusals; this is the forwarded-refusal half), asked with GET and HEAD.
    {
      const bad = [];
      for (const method of ["GET", "HEAD"]) {
        const nm = await apiRequest("file", "/css/datapipelines-theme-nosuch.css", { method, timeoutMs: T.headersMs + T.late + 10000 });
        remember(nm, { context: "S4.upstream-404" });
        await pollRecords();
        if (nm.status !== 404) bad.push(`${method}: status ${nm.status}`);
        if ((nm.headers["content-type"] || "") !== "text/plain") bad.push(`${method}: content-type ${nm.headers["content-type"]}`);
        if (method === "GET" && nm.text() !== "no such theme") bad.push(`${method}: the body is "${nm.text().slice(0, 60)}", not the stand-in's`);
        if (method === "HEAD" && nm.bytes !== 0) bad.push(`${method}: ${nm.bytes} bytes on a HEAD 404`);
        if (nm.headers["set-cookie"] !== undefined) bad.push(`${method}: a Set-Cookie on a 404`);
        if (nm.headers["content-encoding"] !== undefined) bad.push(`${method}: content-encoding ${nm.headers["content-encoding"]} on an identity request`);
        if ((nm.headers["x-content-type-options"] || "") !== "nosniff") bad.push(`${method}: no nosniff on the forwarded 404 (the relay stamps X-Content-Type-Options on every file answer, forwarded or not)`);
        if (!seenRecords.some((r) => r.id === "file" && r.path === "/css/datapipelines-theme-nosuch.css" && r.method === method)) bad.push(`${method}: the stand-in never saw the request (the relay answered its own 404)`);
      }
      sub("S4", "S4.upstream-404", bad.length === 0 ? "PASS" : "FAIL",
        bad.length === 0 ? "GET and HEAD of a pattern-valid but unknown theme answered the upstream's own 404 text/plain, forwarded with no Set-Cookie and nosniff set" : bad.join("; "));
    }

    // S5: the 3 MiB file arrives complete and in order; the pause/resume evidence is instrumented.
    {
      const g = await apiRequest("file", "/js/datapipelines.js", { timeoutMs: T.headersMs + T.late + 30000 });
      const ok = g.status === 200 && g.bytes === JS_SIZE && Buffer.compare(g.body(), jsBody) === 0;
      sub("S5", "S5.completeness", ok ? "PASS" : "FAIL",
        `the 3 MiB script arrived complete and in order (${g.bytes} of ${JS_SIZE} bytes, ${ok ? "byte for byte the stand-in's pattern" : "not the stand-in's bytes"})`);

      if (obsClaim) {
        // C3: the exchange identity for a file: the relayed path (no base path), route "file",
        // no dashboard, no stream, and NO correlation binding — the file branch does not
        // forward the correlation id upstream, so the stand-in cannot attest it. C4 (r9): the
        // identity rides the token at mint time all the same, so even a file record wearing
        // another exchange's token is refused by the ledger entry.
        const s5RequestId = "GET " + filePath(PAUSE_EVIDENCE_PATH).slice(OPT.basePath.length);
        const token = publishToken(OPT.observations, "S5.pause-resume", {
          request_id: s5RequestId, route: "file", dashboard: null, stream: false,
        });
        const s = openStream("file", PAUSE_EVIDENCE_PATH, { headers: { "if-none-match": `relay-check-validator-${token}` }, method: "GET", timeoutMs: 120000, pauseOnResponse: true, freshSocket: true });
        // The reader is paused from the response's first tick, and the answer is bigger than
        // the whole kernel path between the relay and this stopped reader: the relay's write
        // buffer must fill (write() false), its pump must stop reading upstream while the
        // reader is held (the walk's NOBP property), and the drain on resume is what carries
        // the rest of the answer. The pause/resume evidence is then a property of the
        // answer's size against the host's buffer caps, not a race with the transfer's pace.
        // (The r2 design tried to pin a 16 KiB receive window instead — node v24 has no
        // socket buffer-size API, so that pin was always a silent no-op. The 3 MiB file then
        // fit the unpinned kernel path whole: the fast profile still paused per 64 KiB chunk
        // — a chunk equals the write high-water mark there, a structural oscillation — but
        // the TLS-paced full profile writes 16 KiB records under the path's capacity and
        // produced no pause evidence at all.)
        await delay(T.blockFileMs);
        s.resume();
        while (s.ended === null && s.bytes < PAUSE_EVIDENCE_BYTES) await delay(20);
        const obs = await waitForObservation(OPT.observations, token, 5000);
        const complete = s.ended === "end" && s.bytes === PAUSE_EVIDENCE_BYTES;
        if (!obs) {
          sub("S5", "S5.pause-resume", "UNVERIFIED", "the instrumented relay wrote no observation record for the blocked file read");
          incompleteReason("S5.pause-resume has no observation record to judge");
        } else {
          const v = validateObservation(obs, obsClaim, {
            token, case: "S5.pause-resume", request_id: s5RequestId,
            route: "file", dashboard: null, stream: false,
          });
          const walk = v ? null : checkObservationSequence(obs, "file");
          if (v || (walk && walk.notJudgeable)) {
            sub("S5", "S5.pause-resume", "UNVERIFIED", v || walk.notJudgeable);
            incompleteReason("S5.pause-resume's observation record is not judgeable");
          } else if (!complete) {
            sub("S5", "S5.pause-resume", "FAIL", `the blocked file read did not complete (ended ${s.ended} with ${s.bytes} of ${PAUSE_EVIDENCE_BYTES} bytes)`);
          } else if (walk && walk.violation) {
            sub("S5", "S5.pause-resume", "FAIL", walk.violation);
          } else {
            const hwm = obs.events.filter((e) => e && typeof e.retained === "number").reduce((a, e) => Math.max(a, e.retained), 0);
            sub("S5", "S5.pause-resume", "PASS", `the blocked file read resumed and completed, read nothing while paused, and held at most ${hwm} bytes (bound ${T.retainedBound})`);
          }
        }
      } else {
        sub("S5", "S5.pause-resume", "UNVERIFIED", "the file passed on as it arrives needs the instrumented build (--observations); run the self-test's instrumented round");
        incompleteReason("S5.pause-resume is unverified without --observations");
      }
      sub("S5", "S5.bounded", "MANUAL", "R18's bounded memory for files — verified by the pause-resume observation above when the instrumented build is used");
    }
  }
  sub("S6", "S6", "MANUAL", "sign-in for the client's files is the host's choice; they hold no data and are the same for everyone — the examples serve them without sign-in, behind a setting that is off by default");

  // ============================================================================ R24 — the log line
  if (OPT.logFile) {
    try {
      const log = fs.readFileSync(OPT.logFile, "utf8");
      const hits = [];
      const lines = log.split("\n");
      lines.forEach((l, i) => {
        if (l.toLowerCase().includes(FAKE_KEY)) hits.push(`line ${i + 1}: the key`);
        if (l.includes(MARKER)) hits.push(`line ${i + 1}: the marker text`);
      });
      sub("R24", "R24.log-hygiene", hits.length === 0 ? "PASS" : "FAIL",
        hits.length === 0 ? `the fake key and the marker text are in no line of ${OPT.logFile}` : hits.join("; "));
    } catch (e) {
      sub("R24", "R24.log-hygiene", "SKIP", `the log file could not be read: ${e.code || e.message}`);
      incompleteReason("the log file could not be read");
    }
  } else {
    sub("R24", "R24.log-hygiene", "SKIP", "no --log given: the tool cannot check the relay's log");
    incompleteReason("R24 needs --log");
  }

  // ============================================================================ passive: R6, R12, R21, R7, R13, R15
  {
    // R6: the key is in no answer (headers and the text bodies). It judges only when this run
    // actually recorded answers — a scoped run that produced none says SKIP, not a vacuous PASS.
    if (seenAnswers.length === 0) {
      sub("R6", "R6.headers", "SKIP", "no answer of this run was recorded (the exchanges that produce answers were scoped out)");
      sub("R6", "R6.bodies", "SKIP", "no answer of this run was recorded (the exchanges that produce answers were scoped out)");
    } else {
      const h6 = [];
      const b6 = [];
      for (const a of seenAnswers) {
        if (a.headers && Object.entries(a.headers).some(([k, v]) => String(v).toLowerCase().includes(FAKE_KEY))) h6.push(a.context || "an answer's headers");
        if (a.bodyText && a.bodyText.toLowerCase().includes(FAKE_KEY)) b6.push(a.context || "an answer's body");
      }
      sub("R6", "R6.headers", h6.length === 0 ? "PASS" : "FAIL", h6.length === 0 ? "the fake key appears in no answer header" : h6.join("; "));
      sub("R6", "R6.bodies", b6.length === 0 ? "PASS" : "FAIL", b6.length === 0 ? "the fake key appears in no answer body" : b6.join("; "));
    }
    sub("R6", "R6.startup", "MANUAL", "the key is read from the host's secret configuration and the relay refuses to start without it — the fixture regression suite covers the reference's behavior");

    // R7: the closed set, over every API record of this run. The forbidden-header half needs
    // the rich exchange (a browser that actually sent Cookie, Origin, Referer and friends);
    // without it the relay could not have leaked what the browser never sent.
    if (!RUNS.has("R7-rich")) {
      sub("R7", "R7.closed-set", "SKIP", "the rich-header exchange was scoped out of this run, so the forbidden-header half has no evidence");
    } else {
      const allowedApi = new Set(["dp-api-key", "accept", "content-type", "accept-encoding", "dp-correlation-id", "dp-end-user-id", "host", "connection", "content-length", "transfer-encoding"]);
      const forbidden = ["cookie", "authorization", "origin", "referer", "x-forwarded-for", "forwarded", "last-event-id", "user-agent"];
      const r7bad = [];
      const correlations = new Set();
      for (const r of seenRecords) {
        if (!r.path.startsWith("/api/")) continue;
        for (const name of Object.keys(r.headers)) {
          if (!allowedApi.has(name)) r7bad.push(`${r.path}: '${name}' traveled upstream${forbidden.includes(name) ? " (a browser header)" : ""}`);
        }
        if (r.headers["accept-encoding"] !== "identity") r7bad.push(`${r.path}: accept-encoding ${r.headers["accept-encoding"]}`);
        if (r.headers["dp-correlation-id"] !== undefined) {
          const c = r.headers["dp-correlation-id"];
          if (!/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(c)) r7bad.push(`${r.path}: dp-correlation-id is not a version-4 UUID (${c})`);
          if (correlations.has(c)) r7bad.push(`${r.path}: dp-correlation-id reused`);
          correlations.add(c);
        } else {
          r7bad.push(`${r.path}: no dp-correlation-id`);
        }
        if (r.headers.accept !== "application/json" && r.headers.accept !== "text/event-stream") r7bad.push(`${r.path}: accept ${r.headers.accept}`);
        if (r.method === "POST" && r.headers["content-type"] !== "application/json") r7bad.push(`${r.path}: content-type ${r.headers["content-type"]}`);
      }
      sub("R7", "R7.closed-set", r7bad.length === 0 ? "PASS" : "FAIL",
        r7bad.length === 0 ? `${seenRecords.filter((r) => r.path.startsWith("/api/")).length} upstream requests carried exactly DP-API-Key, Accept, Content-Type, Accept-Encoding: identity, DP-Correlation-Id (fresh each time) and the transport framing; a relay may also send DP-End-User-Id, and this tool does not check where its value comes from (R7.end-user); nothing the browser sent traveled` : r7bad.slice(0, 8).join("; ") + (r7bad.length > 8 ? ` (+${r7bad.length - 8} more)` : ""));
    }

    // R12: three pass, three set, nothing else. Pass-headers needs all three evidence families
    // (the config answer, the stream, the six statuses); set-headers and forbidden-absent judge
    // whatever answer kinds this run actually produced and say how many that was.
    const passDeps = RUNS.has("R1-routes") && RUNS.has("mainStream") && RUNS.has("R11-statuses");
    if (!passDeps) {
      sub("R12", "R12.pass-headers", "SKIP", `its evidence (the config answer, the stream, the six statuses) did not all run in this partial run (${scopedWhy})`);
    } else {
      const samples = seenAnswers.filter((a) => ["R1.config", "R11.status", "R7.rich", "R1.parameters"].includes(a.context));
      const passBad = [];
      for (const a of samples) {
        if ((a.contentType || "") !== "application/json") passBad.push(`${a.context}: content-type ${a.contentType}`);
      }
      for (const { sid, a } of statusAnswers) {
        const nn = sid.slice(-2);
        if (a.headers["dp-correlation-id"] !== `standin-corr-${nn}`) passBad.push(`the ${a.status} answer's dp-correlation-id did not pass (${a.headers["dp-correlation-id"]})`);
      }
      const a429 = statusAnswers.find(({ sid }) => sid === ID.s429);
      if (!a429 || a429.a.headers["retry-after"] !== "7") passBad.push("the 429's retry-after did not pass");
      const mainCfg = seenAnswers.find((a) => a.context === "R1.config");
      if (!mainCfg || mainCfg.headers["dp-correlation-id"] !== "standin-corr-main") passBad.push("the success's dp-correlation-id did not pass");
      if (r1Visualizations && r1Visualizations.headers && r1Visualizations.headers["dp-correlation-id"] !== "standin-corr-stream") passBad.push("the stream's dp-correlation-id did not pass");
      sub("R12", "R12.pass-headers", passBad.length === 0 ? "PASS" : "FAIL",
        passBad.length === 0 ? `Content-Type, Retry-After and DP-Correlation-Id passed on a success, all six refusals and the stream (the client sent Accept-Encoding: gzip, br)` : passBad.join("; "));
    }

    const setContexts = ["R1.config", "R1.parameters", "R7.rich", "R9.redirect", "R9.no-headers", "R9.port-closed", "R11.status"];
    const setDeps = RUNS.has("R1-routes") || RUNS.has("R7-rich") || RUNS.has("R9R10") || RUNS.has("R11-statuses") || RUNS.has("mainStream");
    if (!setDeps) {
      sub("R12", "R12.set-headers", "SKIP", "no exchange that produces answers ran in this partial run");
      sub("R12", "R12.forbidden-absent", "SKIP", "no exchange that produces answers ran in this partial run");
    } else {
      const setBad = [];
      let setKinds = 0;
      const checkSet = (headers, label) => {
        if (headers["cache-control"] !== "no-store, no-transform") setBad.push(`${label}: cache-control ${headers["cache-control"]}`);
        if (headers["x-accel-buffering"] !== "no") setBad.push(`${label}: x-accel-buffering ${headers["x-accel-buffering"]}`);
        if (headers["x-content-type-options"] !== "nosniff") setBad.push(`${label}: x-content-type-options ${headers["x-content-type-options"]}`);
      };
      const setSeen = new Set();
      for (const a of seenAnswers) {
        if (setContexts.includes(a.context)) {
          checkSet(a.headers, a.context);
          setSeen.add(a.context);
        }
      }
      setKinds = setSeen.size + (r1Visualizations && r1Visualizations.headers ? 1 : 0);
      // The main stream's answer: the same three, and it really is an event-stream with
      // nothing forbidden on it.
      if (r1Visualizations && r1Visualizations.headers) {
        checkSet(r1Visualizations.headers, "mainStream");
        if ((r1Visualizations.headers["content-type"] || "") !== "text/event-stream") setBad.push(`mainStream: content-type ${r1Visualizations.headers["content-type"]}`);
        if (r1Visualizations.headers["set-cookie"] !== undefined) setBad.push("mainStream: a Set-Cookie on the stream");
        if (r1Visualizations.headers["content-encoding"] !== undefined) setBad.push(`mainStream: content-encoding ${r1Visualizations.headers["content-encoding"]}`);
      }
      sub("R12", "R12.set-headers", setBad.length === 0 ? "PASS" : "FAIL",
        setBad.length === 0 ? `every answer of these routes carries Cache-Control: no-store, no-transform, X-Accel-Buffering: no, X-Content-Type-Options: nosniff (${setKinds} answer kinds ran)` : setBad.join("; "));

      const forbBad = [];
      for (const a of seenAnswers) {
        // File answers (S2, S4, S5) may carry content-encoding from an intermediate hop and are
        // judged by their own rules; the API answers are the ones that must arrive unencoded.
        if (a.context.startsWith("S2 ") || a.context === "S4.304" || a.context === "S4.upstream-404" || a.context.startsWith("S5 ")) continue;
        if (a.headers["set-cookie"] !== undefined) forbBad.push(`${a.context}: a Set-Cookie on an API answer`);
        if (a.headers["content-encoding"] !== undefined) forbBad.push(`${a.context}: content-encoding ${a.headers["content-encoding"]}`);
      }
      if (r1Visualizations && r1Visualizations.headers && r1Visualizations.headers["content-length"] !== undefined) forbBad.push("the stream answer has a Content-Length");
      sub("R12", "R12.forbidden-absent", forbBad.length === 0 ? "PASS" : "FAIL", forbBad.length === 0 ? "no Set-Cookie, no Content-Encoding, no Content-Length on the stream" : forbBad.join("; "));
    }

    // R13: the stream's bytes, both sides. Re-fetch by id: the main stream's record can have
    // been first delivered mid-flight (a second sign-in polls while the stream is open), and
    // the since-cursor never re-delivers it — recordsFor would judge that stale snapshot forever.
    if (!RUNS.has("mainStream")) {
      sub("R13", "R13.stream-hash", "SKIP", "the main stream was scoped out of this run");
    } else {
      const mainRec = (await recordsNow(ID.main)).find((r) => r.path.includes("/runtime/visualizations"));
      const okMain = r1Visualizations && mainRec && r1Visualizations.ended === "end" && r1Visualizations.sha() === mainRec.sentSha;
      const text = r1Visualizations ? Buffer.concat(r1Visualizations.chunks).toString("utf8") : "";
      const hasComment = text.includes(": a comment after frame 5");
      sub("R13", "R13.stream-hash", okMain && hasComment ? "PASS" : "FAIL",
        `the main stream's byte hash matches on both sides (frames, the split frame, the coalesced pair and the comment line; ${r1Visualizations ? r1Visualizations.bytes : 0} bytes)`);
    }

    // R21: every relay-made answer seen so far — the shape the relay itself writes (the
    // reference envelope at proxy.mjs:262), not the upstream's product envelope. It needs the
    // refusal exchanges (R9's redirect and port-closed answers) to have run; otherwise there is
    // nothing to judge and the sub says SKIP instead of a vacuous FAIL.
    if (!RUNS.has("R9R10")) {
      sub("R21", "R21.envelope-passive", "SKIP", "the refusal exchanges that produce relay-made answers were scoped out of this run");
    } else {
      const codes = { "proxy.not_found": 404, "proxy.unauthenticated": 401, "proxy.body_too_large": 413, "proxy.busy": 503, "proxy.upstream_unreachable": 502, "proxy.upstream_invalid": 502, "proxy.upstream_timeout": 504, "proxy.failed": 500 };
      const r21bad = [];
      for (const a of seenAnswers) {
        if (!a.relayMade) continue;
        let body = null;
        try { body = JSON.parse(a.bodyText); } catch { r21bad.push(`${a.context}: the body is not the envelope`); continue; }
        const code = body && body.error && body.error.code;
        if (!code || !codes[code]) { r21bad.push(`${a.context}: code ${code}`); continue; }
        if (a.status !== codes[code]) r21bad.push(`${a.context}: ${code} with status ${a.status}, expected ${codes[code]}`);
        if (!body.error.message || typeof body.error.message !== "string") r21bad.push(`${a.context}: no message text`);
        if (body.error.details === undefined || body.error.details === null || Array.isArray(body.error.details) || typeof body.error.details !== "object") r21bad.push(`${a.context}: details is not an object`);
      }
      const relayMadeCount = seenAnswers.filter((a) => a.relayMade).length;
      sub("R21", "R21.envelope-passive", r21bad.length === 0 && relayMadeCount >= 2 ? "PASS" : "FAIL",
        relayMadeCount < 2 ? `only ${relayMadeCount} relay-made answer(s) were seen (the redirect refusal and the port-closed refusal should each add one)` : `${relayMadeCount} relay-made answers all had the envelope shape, a known code with its status, a message text and object details`);
    }

    // R15: by R14 and R12 — a FAIL in either is a FAIL; both absent (scoped out) is a SKIP.
    {
      const r14subs = subs.filter((s) => s.rule === "R14");
      const r12subs = subs.filter((s) => s.rule === "R12");
      const r14fail = r14subs.some((s) => s.status === "FAIL");
      const r12fail = r12subs.some((s) => s.status === "FAIL");
      const r14judged = r14subs.some((s) => s.status === "PASS" || s.status === "FAIL");
      const r12judged = r12subs.some((s) => s.status === "PASS" || s.status === "FAIL");
      if (r14fail || r12fail) {
        sub("R15", "R15.report", "FAIL",
          `${r14fail ? "R14 failed (a frame or the headers were held)" : "R14 passed"} and ${r12fail ? "R12 failed (a header was added or wrapped)" : "R12 passed"}; what usually breaks it: a hop or server that buffers, compresses or caches the answers of these routes (proxy buffering, gzip, entity-tag filters, loggers that capture a body)`);
      } else if (!r14judged || !r12judged) {
        sub("R15", "R15.report", "SKIP", "R14 or R12 did not run in this partial run, so there is nothing to conclude");
      } else {
        sub("R15", "R15.report", "PASS",
          "R14 passed and R12 passed; what usually breaks it: a hop or server that buffers, compresses or caches the answers of these routes (proxy buffering, gzip, entity-tag filters, loggers that capture a body)");
      }
    }

    // H3: the hop verdict, emitted only by --through-hops (or --only H3) — a full run's hop
    // evidence is folded into R15 instead. It aggregates the rules whose failure means a hop
    // between the browser and the relay transformed, buffered or wrapped an answer, plus the
    // two heartbeat-arrival observations (R16's short evidence, the heartbeat-only stream's
    // long window). A failure is provable from loopback, but a clean pass is not (C5): a
    // checker that talks to the relay directly cannot certify the hop a real browser sits
    // behind, so the best verdict it may print for a clean hop run is MANUAL — what this run
    // judged, and what still needs a person.
    if (OPT.throughHops || (ONLY_WANTED && ONLY_WANTED.includes("H3"))) {
      const hopIds = ["R14.headers-first", "R14.frame-latency", "R12.pass-headers", "R12.set-headers", "R12.forbidden-absent", "R13.stream-hash", "R16.heartbeat-arrival", "H3.heartbeat-arrival"];
      const hopBad = subs.filter((s) => hopIds.includes(s.id) && s.status === "FAIL");
      const hopJudged = subs.some((s) => hopIds.includes(s.id) && (s.status === "PASS" || s.status === "FAIL"));
      const hb = subs.find((s) => s.id === "H3.heartbeat-arrival");
      if (hopBad.length > 0) {
        sub("H3", "H3", "FAIL",
          `${hopBad.map((s) => s.id).join(", ")} failed; what usually breaks it: a hop or server between the browser and the relay that buffers, compresses or caches the answers (proxy buffering, gzip, entity-tag filters, loggers that capture a body)`);
      } else if (hb && hb.status === "UNVERIFIED") {
        sub("H3", "H3", "UNVERIFIED",
          "the heartbeat-only stream never flowed in this run, so the hop judgment has no independent arrival evidence — fix the stand-in/relay path and re-run before trusting any hop conclusion");
      } else if (!hopJudged) {
        sub("H3", "H3", "SKIP", "the hop rules never judged in this run, so there is nothing to conclude");
      } else {
        sub("H3", "H3", "MANUAL",
          `the headers, frames and bytes of the streamed answers survived every hop-adjacent check this run made (R14, R12 and R13 judged, none failed), and the heartbeat-only stream held its whole ${T.hopHbWindow} ms window with the comments still arriving — arrival evidence measured independently of the relay's own claims, and distinct from R16's short 300 ms / 1500 ms disconnect evidence, but still not each hop's documented cutoff: each hop's idle cutoff in the response direction must allow at least 60 s and the browser's total timeout must sit above the longest refresh, settings a person must collect from each hop; a checker that talks to the relay over loopback cannot certify the hop a real browser sits behind — that judgment stays yours; the slow-gated cutoffs were judged only at this run's fast deadlines, so run again with --slow in the full profile to judge them at the relay's real 60 s (R10.stream-idle among them)`);
      }
    }
  }

  // The fixture-owned rules, always MANUAL.
  sub("R2", "R2", "MANUAL", "another method, a fifth path, a query string, a non-UUID id, `..` and encoded separators are refused with 404 proxy.not_found and nothing upstream — the fixture regression suite (modules/web/src/test/js/dashboard-proxy.test.mjs) checks this on the reference; a person checks their own build's behavior");
  sub("R3", "R3.fixture", "MANUAL", "nobody signed in: 401 proxy.unauthenticated, no upstream call — the fixture regression suite holds this for the reference");
  sub("R4", "R4", "MANUAL", "who may open which dashboard: the relay decides by the host's own rules (a refusal is the same 404 as an unknown id, no upstream call) — the host's wiring is a person's check");
  sub("R5", "R5", "MANUAL", "when sign-in rides a cookie, every POST carries the host's usual protection against forged cross-site requests — the host's own behavior");
  sub("R22", "R22", "MANUAL", "a sign-in that ends while a stream is open does not cut the stream (it ends by itself within the refresh limit); the next request is answered by R3 — the fixture holds this");

  // The manifest's schedule is a contract: every case it declares was exercised this run. A
  // scoped or interrupted run leaves a case unfulfilled, and the report says so instead of
  // silently judging less than the manifest promised.
  if (obsClaim) {
    for (const c of obsClaim.schedule) {
      if (!obsCasesRun.has(c)) incompleteReason(`the manifest's ${c} case never ran in this run`);
    }
  }

  // R9's TLS verdict is judged HERE, at the end of the run, not inside the R9R10 section that
  // drove the exchange: the relay writes one observation record per instrumented response as
  // that response completes, and the sections after R9R10 (R18's retained connection, the S
  // file tokens, the streams) keep writing TLS-bearing records long after the section ran. A
  // record written late is still this run's evidence — and still poison when it lies: a record
  // wearing one case's token under another case's name, or a completed event with impossible
  // measurements, must disqualify the handshake it carried whenever the run wrote it. So the
  // walk runs once, over the whole run's records, after every exchange completed (r6 C4).
  if (RUNS.has("R9R10")) {
    // R9.tls is judged from the relay's own observation records when the run claims them — but
    // only from records this run can bind to a request it saw the answer of: a record's
    // correlation id has to appear on an upstream request the stand-in recorded, or in a line of
    // the relay's own log for this run. A shape-perfect record bound to nothing (stale, another
    // relay's, or written by hand) is not judgeable evidence (D2). R9.connect-timer's ceiling is
    // measured by --expect-pending-connect alone — that mode reports it and stops before
    // reaching here — so without it the full profile stays honestly unverified: a completed dial
    // proves a timer exists but says nothing about the ceiling. The fast profile never judges
    // these two even with observations (they are not mandatory there).
    await pollRecords();
    const obsRecs = readObservationRecords();
    if (obsRecs !== null && PROFILE === "full") {
      // A correlation id is bound to the EXCHANGE it traveled on, not merely to "an answer this
      // run saw". Every correlation the run can see is mapped to its exchange's identity. The
      // stand-in's record of the request gives the full identity — the method, the relayed path,
      // the dashboard, the stream flag — for the API routes, which forward the correlation id
      // upstream. For the exchanges the stand-in never saw (a TLS handshake refused before any
      // HTTP byte, the driven untrusted exchange) the relay's own log line names the route and
      // the dashboard but never the path or the stream flag — a partial identity, bound only on
      // the members it can see. A TLS record whose identity names a different exchange than its
      // correlation does (a real correlation, a shape-perfect measurement, a record claiming
      // another request's handshake — the round-5 tls-wrong-exchange counterexample) is not
      // judgeable in either direction.
      const routeOfPath = (p) => {
        if (typeof p !== "string" || !p.startsWith("/api/")) return "file";
        const m = /^\/api\/v1\/dashboards\/([^/]+)\/runtime\/([^/]+)/.exec(p);
        if (!m) return "file";
        return m[2] === "refreshes" ? "abort" : m[2];
      };
      const corrExchange = new Map();
      for (const r of seenRecords) {
        const c = r.headers && r.headers["dp-correlation-id"];
        if (typeof c !== "string" || !c) continue;
        const route = routeOfPath(r.path);
        corrExchange.set(c, {
          request_id: `${r.method} ${String(r.path || "").split("?")[0]}`,
          route,
          dashboard: route === "file" ? null : r.id,
          stream: route === "visualizations",
        });
      }
      const seenCorrelations = new Set(corrExchange.keys());
      // The relay's own log: every request it handled this run logged its correlation id, so a
      // record bound to a logged line belongs to a request this run genuinely saw the answer of
      // (with TLS refused upstream the browser answer carries no correlation id, and the stand-in
      // sees nothing — the log is the relay's account of the answers it gave). A fabricated
      // record carries a correlation that appears nowhere and stays unbound. A logged
      // correlation the stand-in also saw keeps the stand-in's fuller identity.
      if (OPT.logFile) {
        let logText = null;
        try { logText = fs.readFileSync(OPT.logFile, "utf8"); } catch { /* no log yet */ }
        if (logText !== null) {
          for (const line of logText.split("\n")) {
            const trimmed = line.trim();
            if (!trimmed.startsWith("{")) continue;
            try {
              const g = JSON.parse(trimmed);
              if (typeof g.correlation !== "string" || !g.correlation) continue;
              seenCorrelations.add(g.correlation);
              if (!corrExchange.has(g.correlation) && typeof g.route === "string") {
                corrExchange.set(g.correlation, { route: g.route, dashboard: g.dashboard === undefined ? null : g.dashboard });
              }
            } catch { /* not JSON */ }
          }
        }
      }
      let unbound = null;
      let invalid = null;
      const tlsOk = [];
      const tlsBad = [];
      // The driven untrusted exchange's classification, kept apart from the trusted handshakes:
      // drivenVerified — the record says the relay VERIFIED the fixture's untrusted certificate;
      // drivenRefused — it refused it; drivenHttp — it sent HTTP after the untrusted certificate
      // came into play. The stand-in's stats corroborate: handshakes > 0 means a handshake really
      // completed on the UNTRUSTED listener, so a verified record is genuine acceptance, not a
      // late dial that found the restored trusted listener.
      let drivenVerified = false;
      let drivenRefused = false;
      let drivenHttp = false;
      // The driven record is bound to its exchange's own identity, not just to a correlation
      // this run saw: the case this run declared for it (the token's prefix), the request line
      // this run issued, the route, the dashboard, the non-stream flag. The correlation still
      // binds through the relay's log like any other record — only the identity members the run
      // itself can vouch for are added here (the round-6 tls-case-only and
      // tls-refused-request-only counterexamples: a real correlation, a real handshake, a
      // record claiming a case or a request the exchange never carried).
      const drivenExpect = drivenToken !== null ? {
        token: drivenToken,
        case: "R9.tls-untrusted",
        request_id: "POST " + apiPath("parameters", ID.main).slice(OPT.basePath.length),
        route: "parameters",
        dashboard: ID.main,
        stream: false,
      } : null;
      for (const r of obsRecs) {
        if (!Array.isArray(r.events) || !r.events.some((e) => e && (e.ev === "tls_verified" || e.ev === "tls_refused"))) continue;
        // C4: every TLS record is validated like any other observation evidence — schema, run,
        // build, relay, and event clock — BEFORE its correlation is bound to an answer this run
        // saw. A shape-perfect record carrying a real correlation but a corrupt measurement (the
        // r3 tls-bound-malformed counterexample) is not judgeable in either direction: never a
        // PASS, never a FAIL. Refused and unusable evidence outrank a PASS so the person always
        // sees the worst thing the records actually say.
        const isDriven = drivenToken !== null && r.token === drivenToken;
        const v = validateObservation(r, obsClaim, isDriven ? drivenExpect : {});
        if (v) { invalid = v; continue; }
        // The case binds to the run's own manifest: a tokened record claims a case, and the
        // manifest of this run — the account the checker itself wrote, token by token, as it
        // declared each case — is the independent list of which cases this run ever declared.
        // The stand-in cannot supply this binding: the relay's header policy (R7) forwards only
        // content-type, retry-after and the correlation id on runtime routes, so no upstream
        // record ever carries the checker's conditional validator; a record claiming a case the
        // manifest never published (the round-6 tls-case-only counterexample — every record
        // this run claims "unrelated-case") is a case nobody declared, whatever its
        // correlation. Untokened records carry no case to bind ("" is not a claim).
        if (r.token !== null && !obsCasesRun.has(r.case)) {
          invalid = `its case ${JSON.stringify(r.case)} is not one this run's manifest published`;
          continue;
        }
        // C4 (r8): the token binds to the run's own ledger, exactly. The case check above says
        // the record claims a case this run declared; this says the UUID it wears is the one
        // this run handed out for that case — the manifest's case list cannot say that (a
        // prefix is not a token), and no other account exists on the browser side. A tokened
        // record wearing a UUID no run issued (the r8 tls-unpublished-token counterexample:
        // every tokened record forged to one UUID with genuine case prefixes, correlations and
        // handshakes) describes an exchange this run never drove — not judgeable in either
        // direction. Untokened records carry no token to bind (null is not a claim).
        if (r.token !== null && !obsTokensRun.has(r.token)) {
          invalid = `its token ${JSON.stringify(r.token)} is not one this run published`;
          continue;
        }
        const corr = r.correlation_id;
        const bound = typeof corr === "string" && corr !== "" && seenCorrelations.has(corr);
        if (!bound) { unbound = corr; continue; }
        // The bound correlation names ONE exchange, and the record must claim THAT exchange, not
        // just any exchange this run saw. A mismatch — a wrong request, route, dashboard or
        // stream flag — is a record wearing another exchange's correlation: not judgeable in
        // either direction (never a PASS: it cannot certify a handshake this run did watch;
        // never a FAIL: it is not the relay's own account of a broken dial either).
        const ex = corrExchange.get(corr);
        if (ex) {
          const wrong = [];
          if (ex.request_id !== undefined && r.request_id !== ex.request_id) wrong.push(`claims request_id ${JSON.stringify(r.request_id)} where the exchange was ${JSON.stringify(ex.request_id)}`);
          if (ex.route !== undefined && r.route !== ex.route) wrong.push(`claims route ${JSON.stringify(r.route)} where the exchange was ${JSON.stringify(ex.route)}`);
          if (ex.dashboard !== undefined && r.dashboard !== ex.dashboard) wrong.push(`claims dashboard ${JSON.stringify(r.dashboard)} where the exchange was ${JSON.stringify(ex.dashboard)}`);
          if (ex.stream !== undefined && r.stream !== ex.stream) wrong.push(`claims stream ${r.stream} where the exchange was ${ex.stream}`);
          if (wrong.length > 0) {
            invalid = `its correlation id ${corr} was seen on a different exchange: the record ${wrong.join("; ")}`;
            continue;
          }
        }
        // C4 (r9): the token names ONE exchange, and the record must be THAT exchange's
        // evidence — the request, route, dashboard, stream and correlation of the dial whose
        // token was minted at publish time. A record wearing another exchange's GENUINE token
        // (the r9 tls-issued-token-wrong-exchange counterexample: the release record re-wearing
        // the retained exchange's token, with its own genuine correlation and a shape-perfect
        // body that passes every run-level binding above) is refused only here. Not judgeable
        // in either direction — it can never certify a handshake for the exchange it wears,
        // and it is not the relay's own account of a broken dial either. Correlations null
        // means the exchange's own binding is honestly unbound (r10: this is now only the
        // publisher's honest case — the S5 file route, whose stand-in never saw a correlation
        // to attest; the driven dial's own binding is the untrusted window's log slice, so
        // its member IS judged, missing binding included).
        if (r.token !== null) {
          const scope = obsTokensRun.get(r.token);
          if (scope !== undefined) {
            const wrong = [];
            if (scope.request_id !== undefined && r.request_id !== scope.request_id) wrong.push(`claims request_id ${JSON.stringify(r.request_id)} where the token was published for ${JSON.stringify(scope.request_id)}`);
            if (scope.route !== undefined && r.route !== scope.route) wrong.push(`claims route ${JSON.stringify(r.route)} where the token was published for ${JSON.stringify(scope.route)}`);
            if (scope.dashboard !== undefined && r.dashboard !== scope.dashboard) wrong.push(`claims dashboard ${JSON.stringify(r.dashboard)} where the token was published for ${JSON.stringify(scope.dashboard)}`);
            if (scope.stream !== undefined && r.stream !== scope.stream) wrong.push(`claims stream ${r.stream} where the token was published for ${scope.stream}`);
            // C4 (r10, sharpened r11): a scope marked correlationRequired — the driven token,
            // whose exchange the driver itself issued and whose only independent account is
            // the relay's log — is judged on the correlation member even when the binding is
            // missing or unusable. Null means this run never read that account (no --log: the
            // window scan never ran); an ambiguous marker means the window's scan found more
            // parameters lines completing with the driven exchange's own response status than
            // the driver observed requests — which of those lines is the driven exchange's own
            // cannot be told apart, and an ambiguous association is never over-admitted (the
            // r11 counterexample: a genuine concurrent exchange completing inside the window,
            // whose correlation a set-binding would have admitted as the driven dial's own);
            // an empty set means the scan paired the status and found no line at all. Since
            // #1154 the ambiguous marker also carries the fixture's two refusals of the scan's
            // one correlation: the fixture's own record shows it is another exchange, served on
            // the trusted listener (the driven exchange's own line is missing), or the fixture
            // served it on the trusted listener and kept no complete body to compare. All
            // three are records whose particular-exchange identity the run cannot vouch for,
            // so they are refused as unbound — never a silent skip, which was the r9 shape:
            // null skipped qualification, and a substituted record (the r10 counterexample,
            // an earlier genuine parameters record re-wearing the driven token) measured a
            // FAIL on measurements that were not its own.
            if (scope.correlationRequired === true && scope.correlations === null) {
              invalid = `its token's exchange was never bound to its correlation: the relay's log via --log is the only independent account of the dial the token named, and this run has none of it`;
              continue;
            }
            if (scope.correlationRequired === true && scope.correlationAmbiguous !== undefined) {
              invalid = `its token's exchange was never bound to its correlation: ${scope.correlationAmbiguous}`;
              continue;
            }
            if (scope.correlationRequired === true && scope.correlations.size === 0) {
              invalid = `its token's exchange was never bound to its correlation: the untrusted window's scan of the relay's log found no parameters line for dashboard ${JSON.stringify(scope.dashboard)} pairing with the driven exchange's own response status`;
              continue;
            }
            if (scope.correlations !== null && (r.correlation_id === null || !scope.correlations.has(r.correlation_id))) wrong.push(`claims correlation_id ${JSON.stringify(r.correlation_id)} which was not seen on the exchange the token was published for`);
            if (wrong.length > 0) {
              invalid = `its token was published for another exchange: the record ${wrong.join("; ")}`;
              continue;
            }
          }
        }
        // C4 (r6): the handshake verdict is only evidence inside the lifecycle that produced
        // it — dial_start, then connected, then the verdict, then released, the four stages of
        // a dial this run watched end to end. A record whose verdict has no completed dial
        // behind it (the round-6 tls-missing-connected counterexample: every record skips the
        // connected stage) is a handshake that cannot have happened; a record whose release
        // never landed, or whose release carries a byte count no dial could produce, is a
        // measurement the run cannot vouch for. Not judgeable in either direction.
        const evs = r.events;
        const evIdx = (name) => evs.findIndex((e) => e && e.ev === name);
        const dialIdx = evIdx("dial_start");
        const connIdx = evIdx("connected");
        const verdictIdx = evs.findIndex((e) => e && (e.ev === "tls_verified" || e.ev === "tls_refused"));
        const relIdx = evIdx("released");
        if (dialIdx < 0 || connIdx < 0 || verdictIdx < 0 || relIdx < 0 || !(dialIdx < connIdx && connIdx < verdictIdx && verdictIdx < relIdx)) {
          invalid = "its TLS lifecycle never shows dial_start, connected, the handshake verdict and released in order";
          continue;
        }
        // The released event's retained count is the helper's now (C4 r9): every released the
        // record carries is judged there, not only the one this walk indexes.
        // C4 (r7): the event measurement schema applies to every record this walk consumes,
        // not only to the R18/S5 walk — a TLS record's completed dial still reports the bytes
        // it moved, its pauses still carry their retained counts, and a read that completed
        // still counts its bytes. A shape-perfect record whose measurements are garbage (the
        // round-6 tls-release-invalid-completed counterexample: completed events reading a
        // string and writing a negative count, certifying real handshakes) is refused with
        // the same texts the R18 walk uses.
        const schemaBad = validateEventMeasurements(r.events);
        if (schemaBad) { invalid = schemaBad; continue; }
        if (isDriven) {
          for (const e of r.events) {
            if (!e) continue;
            if (e.ev === "tls_verified") drivenVerified = true;
            else if (e.ev === "tls_refused") drivenRefused = true;
            if (e.ev === "headers") drivenHttp = true;
          }
          continue;
        }
        for (const e of r.events) {
          if (!e) continue;
          if (e.ev === "tls_verified") tlsOk.push(e);
          else if (e.ev === "tls_refused") tlsBad.push(e);
        }
      }
      if (tlsBad.length > 0) {
        const codes = [...new Set(tlsBad.map((e) => e.code || "unknown"))].join(", ");
        sub("R9", "R9.tls", "FAIL", `the relay refused the fixture's TLS certificate (${codes}) — its trust store must include the certificate you passed via --stand-in-tls-cert`);
      } else if (invalid !== null) {
        sub("R9", "R9.tls", "UNVERIFIED", `R9.tls's observation record is not judgeable (${invalid})`);
        incompleteReason(`R9.tls's observation record is not judgeable (${invalid})`);
      } else if (unbound !== null) {
        sub("R9", "R9.tls", "UNVERIFIED", `R9.tls's observation record is not judgeable (its correlation id ${unbound} matches no answer this run saw)`);
        incompleteReason(`R9.tls's observation record is not judgeable (its correlation id ${unbound} matches no answer this run saw)`);
      } else if (drivenVerified && drivenStats.handshakes > 0) {
        sub("R9", "R9.tls", "FAIL", "the relay verified the fixture's UNTRUSTED certificate — a certificate you did not pass. Its trust store must not include it: an upstream whose certificate everyone trusts cannot certify the refusal half");
        incompleteReason("R9.tls failed: the relay verified the fixture's untrusted certificate");
      } else if (drivenHttp) {
        sub("R9", "R9.tls", "FAIL", "the relay sent HTTP upstream after the fixture's untrusted certificate was rejected — it must refuse the handshake before any HTTP byte");
        incompleteReason("R9.tls failed: HTTP reached the fixture after the untrusted certificate was rejected");
      } else if (drivenToken && drivenRefused && (drivenStats.attempts > 1 || drivenStats.handshakes > 0 || drivenStats.requests > 0)) {
        // #1154: below both FAIL branches, a refusal is certified only when the untrusted listener counted this one
        // dial and nothing else. Zero dials is not this branch: it keeps the sentence of the branch below.
        sub("R9", "R9.tls", "UNVERIFIED", `the relay's refusal of the untrusted certificate is unobserved: the fixture counted ${drivenStats.attempts} dial(s), ${drivenStats.handshakes} completed handshake(s) and ${drivenStats.requests} request(s) on its untrusted listener in the window, and one refused dial with no handshake and no request is the only count that names this exchange`);
        incompleteReason("R9.tls's untrusted-certificate half is unobserved: the untrusted listener counted more than this exchange's one refused dial");
      } else if (drivenToken && drivenRefused && drivenStats.attempts > 0 && drivenFinalReadWhy !== null) {
        // #1154 (the owner's ruling of 2026-12-01): a refused handshake leaves the fixture no record, so the log line's
        // match to the request is INFERRED, and it is certified only by one line that the final read of the window
        // shows under the bound correlation — whichever fixture record, or none, stood behind the binding. Every PASS
        // for a refused handshake passes here; a measured FAIL above never does.
        sub("R9", "R9.tls", "UNVERIFIED", `the relay's refusal of the untrusted certificate is unobserved: ${drivenFinalReadWhy}`);
        incompleteReason("R9.tls's untrusted-certificate half is unobserved: the final read of the relay's log does not show the one line the refusal is bound by");
      } else if (drivenToken && !(drivenRefused && drivenStats.attempts > 0)) {
        let why;
        if (drivenObs && drivenVerified) why = "the relay's dial missed the untrusted-certificate window (it verified the trusted certificate after the fixture was restored)";
        else if (!drivenObs) why = "the exchange left no observation record to judge";
        else if (drivenStats.attempts === 0) why = "the relay never dialed the fixture while it presented the untrusted certificate";
        else why = "the exchange's record shows no TLS refusal to judge";
        sub("R9", "R9.tls", "UNVERIFIED", `the relay's refusal of the untrusted certificate is unobserved: ${why}`);
        incompleteReason(`R9.tls's untrusted-certificate half is unobserved: ${why}`);
      } else if (!drivenConfigured && tlsOk.length > 0) {
        sub("R9", "R9.tls", "UNVERIFIED", "the trusted handshakes alone cannot carry R9.tls — this run never watched the relay refuse a certificate it was not given. Pass --stand-in-tls-untrusted-cert/--stand-in-tls-untrusted-key (a second certificate the relay must NOT trust) so the check can drive that refusal too");
        incompleteReason("R9.tls needs the untrusted-certificate half: pass --stand-in-tls-untrusted-cert/--stand-in-tls-untrusted-key");
      } else if (tlsOk.length > 0) {
        sub("R9", "R9.tls", "PASS", `the relay completed ${tlsOk.length} verified TLS handshake(s) upstream, each bound to an answer this run saw, and refused the fixture's untrusted certificate before any HTTP byte`);
      } else {
        sub("R9", "R9.tls", "UNVERIFIED", "no TLS handshake was observed — the upstream is not TLS, or the relay is not the instrumented build");
        incompleteReason("R9.tls stays unverified even with --observations: no TLS handshake was observed — a full-profile verdict needs a TLS upstream (pass --stand-in-tls-cert/--stand-in-tls-key)");
      }
      sub("R9", "R9.connect-timer", "UNVERIFIED", "the dial ceiling is not visible to the browser side (D6); run --expect-pending-connect to measure it");
    } else if (ONLY_WANTED) {
      sub("R9", "R9.tls", "SKIP", `scoped out of this run (${scopedWhy})`);
      sub("R9", "R9.connect-timer", "SKIP", `scoped out of this run (${scopedWhy})`);
    } else if (PROFILE === "fast") {
      sub("R9", "R9.tls", "SKIP", "the fast profile does not judge the dial and TLS subproperties");
      sub("R9", "R9.connect-timer", "SKIP", "the fast profile does not judge the dial and TLS subproperties; use --expect-pending-connect to measure the ceiling");
    } else {
      sub("R9", "R9.tls", "UNVERIFIED", "no --observations given: the TLS handshake is not visible to the browser side (D6)");
      sub("R9", "R9.connect-timer", "UNVERIFIED", "no --observations given and no --expect-pending-connect: the connect deadline is not visible to the browser side (D6)");
      incompleteReason("R9.tls needs --observations in the full profile");
    }
  }

  // The one complete call: only a run that walked every exchange synthesizes its missing
  // mandatory rows. The early returns above (the 401 probe, the connect-deadline mode) stay
  // partial by design.
  report({ complete: true });
}

// ------------------------------------------------------------------------------- observation interchange

// The relay's own observation records, one JSON line per instrumented request. Null = the run
// made no claim (--observations absent); an array (possibly empty) = the records this run can
// see: same relay port, written after this run started (a 5 s skew allowance for a relay on
// another host). A torn last line (being written right now) is skipped, not fatal.
function readObservationRecords() {
  if (!OPT.observations) return null;
  const file = path.join(OPT.observations, "records.jsonl");
  let text;
  try { text = fs.readFileSync(file, "utf8"); } catch (e) { if (e.code === "ENOENT") return []; usage(`could not read ${file}: ${e.message}`); }
  const records = [];
  for (const line of text.split("\n")) {
    if (!line.trim()) continue;
    try { records.push(JSON.parse(line)); } catch { /* a torn line being written */ }
  }
  return records.filter((r) => r && Number(r.relay_port) === relayPort && typeof r.at === "number" && r.at >= runStartedAt - 5000);
}

// C3: a manifest older than this was written for a previous session's relay and may carry its
// leftover records.jsonl; one dated in the future is a clock skew the records' own timestamps
// cannot be trusted against. Both are refused at claim time — stale evidence is never judged.
const OBS_MANIFEST_MAX_AGE_MS = 3600000;
const OBS_MANIFEST_SKEW_MS = 300000;
function claimObservations(dir, expectedBuild) {
  try {
    const manifest = JSON.parse(fs.readFileSync(dir + "/manifest.json", "utf8"));
    if (manifest.schema_version !== 1) { incompleteReason("the observation manifest's schema is not 1"); return null; }
    if (manifest.expected_build !== expectedBuild) { incompleteReason("the observation manifest expects a different relay build"); return null; }
    if (manifest.status !== "new") { incompleteReason("the observation run was already claimed (stale run data)"); return null; }
    const createdAt = Date.parse(manifest.created_at);
    const claimTime = Date.now();
    if (!Number.isFinite(createdAt)) { incompleteReason("the observation manifest's created_at is not a timestamp"); return null; }
    if (createdAt < claimTime - OBS_MANIFEST_MAX_AGE_MS) { incompleteReason(`the observation manifest is stale (created ${Math.round((claimTime - createdAt) / 60000)} minutes ago, bound ${OBS_MANIFEST_MAX_AGE_MS / 60000} minutes)`); return null; }
    if (createdAt > claimTime + OBS_MANIFEST_SKEW_MS) { incompleteReason("the observation manifest is dated in the future (clock skew)"); return null; }
    fs.renameSync(dir + "/manifest.json", dir + "/manifest.claimed.json");
    const schedule = Array.isArray(manifest.schedule) ? manifest.schedule.map((s) => s && s.case).filter((c) => typeof c === "string") : [];
    return { runId: manifest.run_id, claimTime, schedule };
  } catch (e) {
    incompleteReason(`the observation manifest could not be claimed: ${e.code || e.message}`);
    return null;
  }
}
// The token ledger accumulates: one line per case the run exercises, so a second run (or an
// interrupted one) never clobbers the first's evidence. The token itself travels on the wire —
// in the POST body as relay_check_case, and as an If-None-Match validator — so the instrumented
// relay copies it into its record without any shared file coupling.
const obsCasesRun = new Set();
// C4 (r8): the run's own token ledger. Every token publishToken mints is remembered here, so
// a consumer binds a tokened record to THE token this run issued — not just to a case the
// manifest published. The manifest's case list says which cases ran; it says nothing about
// which UUIDs were handed out (the r8 tls-unpublished-token counterexample: records wearing a
// published case's prefix with a UUID no run ever issued, certified as trusted handshakes
// while the R18 walk refused them for the tokens alone). Filled as each case is declared,
// read by the walks that consume records.
// C4 (r9): the ledger is a Map, and each entry is the EXCHANGE its token was published for —
// the request, route, dashboard and stream of the dial whose evidence the token was minted to
// name, plus (once the driver can bind it) the correlation ids that exchange actually traveled
// under. The token is not a run-wide pass: it names ONE exchange's evidence, and a record
// wearing another exchange's genuine token (the r9 tls-issued-token-wrong-exchange
// counterexample: the release record re-wearing the retained exchange's token, with its own
// genuine correlation and shape, passing every run-level binding) is refused only by this
// entry. Correlations start null — an unbound member is never guessed (r9: the driven
// exchange's log scan could not isolate one dial; r10: the window's byte slice plus the
// stand-in-seen exclusion could; r11: the slice's surviving lines are paired with the
// driven request's OWN response status, and a window whose lines outnumber the driver's
// observed requests is an ambiguous association — refused, never over-admitted — so the
// driven scope is bound directly and marked correlationRequired, and a missing, ambiguous
// or empty binding is judged, not skipped) and stays null until bindTokenCorrelations has
// a set to bind. The identity members are minted once, at publish time, from the exchange
// the checker is about to drive; the later writers of correlations are
// bindTokenCorrelations (the observed exchanges) and the driven window's own binding
// (correlationRequired marks which; correlationAmbiguous carries the refusal reason). #1154:
// that binding also asks the fixture's own records — one correlation that carried the driven
// request to the untrusted listener names the exchange; a scanned correlation the trusted
// listener alone served, as another request, leaves the set or refuses it — and never moves
// the log's own ambiguity refusal, which runs first.
const obsTokensRun = new Map();
function publishToken(dir, caseName, scope = {}) {
  // C3: the token carries its case name before the colon, so the record's own `case` member
  // and the exchange the checker asked for are one fact, not two that can drift apart.
  const token = `${caseName}:${crypto.randomUUID()}`;
  obsCasesRun.add(caseName);
  obsTokensRun.set(token, { correlations: null, ...scope });
  const file = path.join(dir, "tokens.json");
  let entries = [];
  try { entries = JSON.parse(fs.readFileSync(file, "utf8")); } catch { /* the first token */ }
  entries.push({ case: caseName, token, at: new Date().toISOString(), ...scope });
  fs.writeFileSync(file, JSON.stringify(entries, null, 2) + "\n");
  return token;
}
// Binds the correlation ids the token's exchange actually traveled under — called by the
// driver once its own account of the exchange exists (the stand-in's records for R18, the
// relay's log for the pending-connect probe). Binding only ever narrows: an empty set is left
// unbound rather than pinned to nothing, so an exchange nobody can attest stays honestly
// unbound instead of silently trusted.
function bindTokenCorrelations(token, correlations) {
  if (correlations.size === 0) return;
  const scope = obsTokensRun.get(token);
  if (scope !== undefined) scope.correlations = correlations;
}
async function waitForObservation(dir, token, timeoutMs) {
  const t0 = Date.now();
  for (;;) {
    let lines = [];
    try { lines = fs.readFileSync(dir + "/records.jsonl", "utf8").split("\n").filter(Boolean); } catch { /* not yet */ }
    for (const l of lines) {
      try {
        const r = JSON.parse(l);
        if (r.token === token) return r;
      } catch { /* a torn line being written */ }
    }
    if (Date.now() - t0 > timeoutMs) return null;
    await delay(100);
  }
}
// C3: the full member set an observation record may carry. The validator rejects a record with
// a member outside this list (a renamed or speculative member is a schema change, not evidence)
// and a record missing one of them — every member is load-bearing for some verdict.
const OBS_REQUIRED_MEMBERS = [
  "schema_version", "kind", "run_id", "build", "relay_port", "token", "case", "request_id",
  "relay_base", "correlation_id", "route", "dashboard", "stream", "events", "at",
];
const OBS_REQUIRED_MEMBERS_SET = new Set(OBS_REQUIRED_MEMBERS);
// `expect` (optional) binds the record to ONE exchange this run actually performed: the token it
// published, the case it asked for, the request it issued, and — for API routes, where the relay
// forwards the correlation id upstream — the correlation ids the stand-in saw. A record that
// describes a different exchange, a different relay, or a different run is never evidence, in
// either direction. Undefined members are not bound.
function validateObservation(rec, claim, expect) {
  if (!rec || typeof rec !== "object" || Array.isArray(rec)) return "the observation record is not a JSON object";
  for (const k of Object.keys(rec)) {
    if (!OBS_REQUIRED_MEMBERS_SET.has(k)) return `the observation record carries a member the schema does not define: ${k}`;
  }
  for (const m of OBS_REQUIRED_MEMBERS) {
    if (!(m in rec)) return `the observation record is missing its ${m} member`;
  }
  if (rec.schema_version !== 1) return "the observation record's schema_version is not 1";
  if (rec.kind !== "relay-check-observation") return "the observation record's kind is not relay-check-observation";
  if (rec.run_id !== claim.runId) return "the observation record's run id does not match the manifest";
  if (rec.build !== OPT.relayBuild) return "the observation record's build does not match --relay-build";
  if (String(rec.relay_port) !== String(relayPort)) return `the observation record's relay port ${rec.relay_port} is not ${relayPort}`;
  if (rec.relay_base !== relayOrigin) return `the observation record's relay endpoint is ${JSON.stringify(rec.relay_base)}, not ${JSON.stringify(relayOrigin)} — a record from another relay`;
  if (typeof rec.token !== "string" && rec.token !== null) return "the observation record's token is neither a string nor null";
  if (typeof rec.case !== "string") return "the observation record's case is not a string";
  // C4 (r7): the token and the case must agree — a token is `${case}:${uuid}`, so a tokened
  // record claiming a different case is a record wearing one case's token under another
  // case's name (the round-6 tls-published-wrong-case counterexample: a record tokened for
  // the driven TLS case claiming a case this run did publish — for another exchange). An
  // untokened record claims nothing, so its case must be empty: a nonempty case beside a
  // null token (the round-6 tls-unrelated-untokened-case counterexample) names a case
  // nothing can bind — no token carries it, and no manifest ever published it. This is a
  // property of the record itself, before any run-specific binding, so every consumer of
  // every record gets the same refusal.
  if (rec.token !== null) {
    const tokenCase = rec.token.split(":")[0];
    if (rec.case !== tokenCase) return `the observation record's case is ${JSON.stringify(rec.case)}, not the case its token names (${JSON.stringify(tokenCase)})`;
  } else if (rec.case !== "") {
    return `the observation record has no token but claims the case ${JSON.stringify(rec.case)}`;
  }
  if (typeof rec.request_id !== "string" || rec.request_id === "") return "the observation record's request_id is not a non-empty string";
  if (typeof rec.correlation_id !== "string" && rec.correlation_id !== null) return "the observation record's correlation_id is neither a string nor null";
  if (typeof rec.route !== "string") return "the observation record's route is not a string";
  if (typeof rec.dashboard !== "string" && rec.dashboard !== null) return "the observation record's dashboard is neither a string nor null";
  if (typeof rec.stream !== "boolean") return "the observation record's stream is not a boolean";
  // The freshness floor is the same one the record reader applies (run start, minus the 5 s
  // cross-host clock-skew tolerance), not the claim instant: the run's own probe exchange is
  // answered — and recorded — before the manifest is claimed at the top of the exchange section.
  // A record from a previous session is caught here (it predates the run), and the manifest's
  // single-claim status is the real guard against leftovers between sessions.
  if (typeof rec.at !== "number" || !Number.isFinite(rec.at) || rec.at < runStartedAt - 5000) return "the observation record is stale (written before this run started)";
  if (!Array.isArray(rec.events) || rec.events.length === 0) return "the observation record carries no events";
  // Every event must carry its own name, a nonnegative sequence number that strictly increases,
  // and a monotonic time that starts at zero and never runs backwards: a record that fails any
  // of these is not evidence, in either direction.
  let prev = -1;
  let prevMono = -Infinity;
  for (const e of rec.events) {
    if (!e || typeof e !== "object" || typeof e.ev !== "string") return "the observation record has an event without a name";
    if (typeof e.seq !== "number" || !Number.isFinite(e.seq) || e.seq < 0) return "the observation record has an event with an invalid sequence number";
    if (e.seq <= prev) return "the observation record's event sequence numbers are not strictly increasing";
    prev = e.seq;
    if (typeof e.mono_ms !== "number" || !Number.isFinite(e.mono_ms)) return "the observation record has an event without a monotonic time";
    if (e.mono_ms < 0) return "the observation record has an event with a negative monotonic time";
    if (e.mono_ms < prevMono) return "the observation record's event times are not nondecreasing";
    prevMono = e.mono_ms;
    if (e.ev === "connected") {
      // C3 (r6): dial_ms is a required measurement of the connected event, not an optional
      // extra — a record whose dial is undocumented is not judgeable evidence of one.
      if (!("dial_ms" in e)) return "the observation record's connected event is missing its dial_ms measurement";
      if (typeof e.dial_ms !== "number" || !Number.isFinite(e.dial_ms) || e.dial_ms < 0) {
        return "the observation record's connected event has an invalid dial_ms";
      }
    }
  }
  if (expect) {
    if (expect.token !== undefined && rec.token !== expect.token) return `the observation record's token is not the token this run published for ${expect.case}`;
    if (expect.case !== undefined && rec.case !== expect.case) return `the observation record's case is ${JSON.stringify(rec.case)}, not ${JSON.stringify(expect.case)}`;
    if (expect.request_id !== undefined && rec.request_id !== expect.request_id) return `the observation record's request_id is ${JSON.stringify(rec.request_id)}, not ${JSON.stringify(expect.request_id)}`;
    if (expect.route !== undefined && rec.route !== expect.route) return `the observation record's route is ${JSON.stringify(rec.route)}, not ${JSON.stringify(expect.route)}`;
    if (expect.dashboard !== undefined && rec.dashboard !== expect.dashboard) return `the observation record's dashboard is ${JSON.stringify(rec.dashboard)}, not ${JSON.stringify(expect.dashboard)}`;
    if (expect.stream !== undefined && rec.stream !== expect.stream) return `the observation record's stream is ${rec.stream}, not ${expect.stream}`;
    if (expect.correlations !== undefined && (rec.correlation_id === null || !expect.correlations.has(rec.correlation_id))) {
      return `the observation record's correlation_id ${JSON.stringify(rec.correlation_id)} is not one this run saw for this exchange`;
    }
  }
  return null;
}
// C4 (r7): the measurement schema every event owes, for the consumers that judge whole
// records at once. The R18/S5 walk enforces these event by event inside its own loop (the
// messages below are the same texts, so a refusal reads identically wherever it fires);
// the TLS walk and any other whole-record consumer gets the same refusal through this
// helper, so no consumed record carries a measurement nobody could have taken. The
// connected event's dial_ms is validateObservation's own check. The released event's
// retained count was each consumer's own in r7 — but a consumer that measures a record's
// timeline must judge EVERY event it carries, and a second released the consumer's
// find-first/last read never reached (the r9 probe-duplicate-release-invalid
// counterexample: the last released measured clean while an earlier twin carried -1) is a
// measurement nobody judged. The helper owns it now: every released event, wherever it
// sits, carries a well-typed nonnegative retained count or the record is not judgeable.
// Returns the not-judgeable message, or null when every present event's measurement is
// well-typed.
function validateEventMeasurements(events) {
  for (const e of events) {
    if (!e) continue;
    if (e.ev === "writer_paused" || e.ev === "writer_progress") {
      if (typeof e.retained !== "number" || !Number.isFinite(e.retained)) return `a ${e.ev} event is missing its retained byte measurement`;
      if (e.retained < 0) return `a ${e.ev} event carries a negative retained byte measurement (${e.retained})`;
    } else if (e.ev === "read_completed") {
      if (typeof e.bytes !== "number" || !Number.isFinite(e.bytes) || e.bytes < 0) return "a read_completed event carries an invalid byte count";
    } else if (e.ev === "completed") {
      if (typeof e.read_bytes !== "number" || !Number.isFinite(e.read_bytes) || typeof e.written_bytes !== "number" || !Number.isFinite(e.written_bytes)) return "a completed event is missing its read/written byte measurements";
      if (e.read_bytes < 0 || e.written_bytes < 0) return "a completed event carries a negative byte measurement";
    } else if (e.ev === "released") {
      if (typeof e.retained !== "number" || !Number.isFinite(e.retained) || e.retained < 0) return `a released event carries an invalid retained byte count (${JSON.stringify(e.retained)})`;
    }
  }
  return null;
}
// The event sequence is the evidence. The WALK below judges the property the record exists
// for — the relay reads nothing upstream while its writer is paused (the NOBP property) — and
// every measurement an event owes must be present and well-typed, or the record is not
// judgeable. The SKELETON regexes judge the lifecycle order; read events are deliberately
// absent from them because a correct relay reads freely BETWEEN pauses — only a read DURING
// a pause is a violation, and the walk is what catches it. Event names: dial_start,
// connected{dial_ms}, tls_verified, tls_refused{code}, headers, writer_paused{retained},
// writer_progress{retained}, writer_resumed, read_requested, read_completed{bytes},
// read_terminal, completed{read_bytes, written_bytes}, disconnected, released{retained}.
// The release skeleton tolerates one final pause that never resumed — the browser left while
// the writer was paused, so the resume never happens by design.
const OBS_RETAINED_SEQ = /^dial_start, connected, (tls_verified, )?headers, (writer_paused, (writer_progress, )*writer_resumed, )+completed, released$/;
const OBS_RELEASE_SEQ = /^dial_start, connected, (tls_verified, )?headers, (writer_paused, (writer_progress, )*writer_resumed, )*(writer_paused, (writer_progress, )*)?disconnected, released$/;
const OBS_FILE_SEQ = /^dial_start, connected, (tls_verified, )?headers, (writer_paused, (writer_progress, )*writer_resumed, )*completed, released$/;
const OBS_SEQ_BY_KIND = { retained: OBS_RETAINED_SEQ, release: OBS_RELEASE_SEQ, file: OBS_FILE_SEQ };
// Returns null when the record is clean; { violation } when it PROVES the relay broke the
// contract (a FAIL); { notJudgeable } when a measurement the verdict depends on is missing or
// ill-typed (an UNVERIFIED, never a FAIL). The walk stops at the first violation it can prove.
function checkObservationSequence(rec, kind) {
  const events = rec.events;
  let notJudgeable = null;
  let paused = false;
  let readsRequested = 0;
  let readsCompleted = 0;
  let readsTerminal = 0;
  let readBytesObserved = 0;
  let completedEv = null;
  let orderMessage = null;
  let pauses = 0;
  let resumes = 0;
  // C3 (r7): the read window — a read is a pull on an upstream the relay still owns, so it
  // belongs after the response headers arrived and before the stream's end (completed,
  // disconnected) or the exchange's release. The round-6 reads-after-release counterexample
  // moved every read after released: the counts still balanced, the skeleton (which
  // deliberately ignores reads) still matched, and the record certified a pump that read
  // only when the relay owned nothing upstream. A read outside the window is judgeability,
  // not a provable fault — the record's shape is not the shape any exchange's pump can
  // produce — so the walk refuses it without a verdict and skips the event entirely: its
  // counts must not rebalance a window it never belonged to.
  let readWindowOpen = false;
  for (const e of events) {
    if (e.ev === "writer_paused" || e.ev === "writer_progress") {
      if (typeof e.retained !== "number" || !Number.isFinite(e.retained)) { notJudgeable ||= `a ${e.ev} event is missing its retained byte measurement`; continue; }
      // C3 (r5): a negative measurement is not a measurement at all — a record carrying one
      // can prove nothing, so it is refused without a verdict rather than trusted.
      if (e.retained < 0) { notJudgeable ||= `a ${e.ev} event carries a negative retained byte measurement (${e.retained})`; continue; }
      // The retained bytes AT a pause are bounded, not merely reported: the kernel and the
      // parser may deliver a window beyond the relay's own high-water mark before its write
      // blocks, but never beyond the contract's bound — a writer sitting paused on more than
      // the bound is buffering beyond it, whatever the read events show.
      if (e.retained > T.retainedBound) return { violation: `the writer paused holding ${e.retained} bytes of one stream (bound ${T.retainedBound})` };
      if (e.ev === "writer_paused") { paused = true; pauses += 1; }
    } else if (e.ev === "writer_resumed") {
      paused = false;
      resumes += 1;
    } else if (e.ev === "read_requested" || e.ev === "read_completed" || e.ev === "read_terminal") {
      // C3 (r7): see readWindowOpen above — a read outside the window is refused as
      // judgeability before the paused check can judge it, and its counts never enter the
      // record's accounting.
      if (!readWindowOpen) {
        notJudgeable ||= `a ${e.ev} event arrived outside the read window (reads happen after headers and before completed, disconnected or released)`;
        continue;
      }
      // A read while the writer is paused is buffering beyond the bound (the NOBP property):
      // the relay must stop reading upstream when nothing is draining downstream. This is the
      // first violation the walk can prove, so it stops here — a bounded fixture never reads
      // further than the first real extra read.
      if (paused) {
        const bytes = e.ev === "read_completed" && typeof e.bytes === "number" ? ` ${e.bytes} bytes of` : "";
        return { violation: `the relay read${bytes} upstream while the writer is paused (buffering beyond the bound)` };
      }
      if (e.ev === "read_requested") {
        // C3 (r6): the pump pulls one read at a time — a second request before the first
        // completed describes no sequential reader — and no read follows the terminal pull
        // that ended the stream. Both are visible only in the event ORDER (a dropped request
        // can rebalance the counts), so the walk records them here, in place, and applies
        // them AFTER the balance checks: a record whose pairs do not balance is diagnosed as
        // unbalanced first, and the order diagnosis is what a rebalanced corruption owes.
        if (readsTerminal > 0) orderMessage ||= "a read_requested event arrived after the terminal read ended the stream";
        else if (readsRequested - readsCompleted - readsTerminal > 0) orderMessage ||= "a read_requested event arrived while another read was still outstanding (the pump pulls one read at a time)";
        readsRequested += 1;
      } else if (e.ev === "read_completed") {
        // C3 (r5): a byte count that is not a non-negative finite number is not a measurement —
        // the record is refused without a verdict, like any other corrupted member.
        if (typeof e.bytes !== "number" || !Number.isFinite(e.bytes) || e.bytes < 0) { notJudgeable ||= "a read_completed event carries an invalid byte count"; continue; }
        readsCompleted += 1;
        // Every completed read must answer a requested one: a record whose read pairs do not
        // balance does not describe the upstream the relay actually pulled.
        if (readsCompleted + readsTerminal > readsRequested) notJudgeable ||= "a read_completed event has no matching read_requested";
        else readBytesObserved += e.bytes;
      } else {
        // C3 (r6): the terminal pull is an explicit event — the stream ends once, and which
        // request it closed is judged by the balance checks at the end of the walk, where the
        // whole record's accounting is known.
        readsTerminal += 1;
      }
    } else if (e.ev === "released") {
      readWindowOpen = false;
      // The release is the cleanup boundary: after it the relay owns nothing of the exchange.
      // The measurement is taken after the buffers actually drained (or were destroyed), so
      // zero is exact — not a bound with tolerance for bytes still flushing to the socket.
      if (typeof e.retained !== "number" || !Number.isFinite(e.retained)) { notJudgeable ||= "a released event is missing its retained byte measurement"; continue; }
      if (e.retained < 0) { notJudgeable ||= "a released event carries a negative retained byte measurement"; continue; }
      if (e.retained !== 0) return { violation: `the relay still held ${e.retained} bytes of one stream after the release (zero required)` };
    } else if (e.ev === "completed") {
      readWindowOpen = false;
      if (typeof e.read_bytes !== "number" || !Number.isFinite(e.read_bytes) || typeof e.written_bytes !== "number" || !Number.isFinite(e.written_bytes)) { notJudgeable ||= "a completed event is missing its read/written byte measurements"; continue; }
      // C3 (r5): the negative check must precede the bound: a negative read count makes the
      // difference negative too, which no bound ever flags — the record is refused instead.
      if (e.read_bytes < 0 || e.written_bytes < 0) { notJudgeable ||= "a completed event carries a negative byte measurement"; continue; }
      if (e.read_bytes - e.written_bytes > T.retainedBound) {
        return { violation: `the relay read ${e.read_bytes} bytes but wrote ${e.written_bytes} (the ${e.read_bytes - e.written_bytes} byte difference exceeds the ${T.retainedBound} bound)` };
      }
      completedEv = e;
    } else if (e.ev === "headers") {
      readWindowOpen = true;
    } else if (e.ev === "disconnected") {
      readWindowOpen = false;
    }
  }
  // A record with no upstream read lifecycle describes no pump this checker can reason about;
  // a file record without a paused AND resumed writer lacks the very evidence the file case
  // exists for — the checker blocked the reader, so a correct relay must show both.
  if (readsRequested === 0) notJudgeable ||= "the record shows no upstream read lifecycle (no read_requested events)";
  if (kind === "file" && (pauses === 0 || resumes === 0)) notJudgeable ||= "the file record shows no paused and resumed writer (the pause/resume evidence is this case's subject)";
  // C3 (r6): the pump pulls sequentially, so a genuine record can have at most ONE read
  // requested and not completed (a pull in flight when the exchange was destroyed mid-stream —
  // the release case's own shape). The terminal pull that finds the stream done is an explicit
  // read_terminal event, never an unmatched request; a larger gap means reads were requested
  // whose completions the record never carried — a corrupted record that cannot describe the
  // upstream the relay actually pulled.
  if (readsRequested - readsCompleted - readsTerminal > 1) notJudgeable ||= `the record's read pairs do not balance (${readsRequested} read_requested, ${readsCompleted} read_completed, ${readsTerminal} read_terminal)`;
  // C3 (r6): a stream that completed pulled to its terminal end: every read request is closed
  // by a read_completed or by the terminal event itself, and the completed event's own
  // read_bytes is exactly the bytes the read_completed events carried — a count no unmatched
  // request can stand in for. A completed event with no read accounting at all is the same
  // corruption: the record claims a whole stream no read delivered.
  if (completedEv) {
    if (readsRequested !== readsCompleted + readsTerminal) notJudgeable ||= `the completed stream's read pairs do not balance (${readsRequested} read_requested, ${readsCompleted} read_completed, ${readsTerminal} read_terminal)`;
    else if (completedEv.read_bytes !== readBytesObserved) notJudgeable ||= `the completed event claims ${completedEv.read_bytes} read bytes but its read_completed events carry ${readBytesObserved}`;
  }
  // C3 (r7): a stream that completed pulled to its terminal end — the pull that finds the end
  // is an explicit read_terminal event, exactly one, because the stream ends once. A
  // completed stream with none has no evidence any pull found the end: the round-6
  // missing-terminal-balanced counterexample removed the terminal pull and its request
  // together, so the counts stayed balanced while the record certified a stream nobody
  // pulled to its end; more than one claims the stream ended twice. The check rides after
  // the balance checks on purpose — a record whose pairs do not balance is diagnosed as
  // unbalanced first. Disconnected (release-case) streams are NOT required to show a
  // terminal pull: the browser's leave interrupts the pump mid-flight, and the outstanding
  // bound above is what judges that shape.
  if (completedEv && readsTerminal !== 1) notJudgeable ||= `the completed stream does not end in its terminal pull (${readsTerminal} read_terminal events, exactly 1 required)`;
  if (orderMessage) notJudgeable ||= orderMessage;
  // C3 (r5): the skeleton is judgeability, not a provable fault — a wrong order means the
  // record's shape is not the shape the contract defines for this case, so the walk refuses
  // it without a verdict (the walk's own loop returns still decide every provable violation).
  const names = events.filter((e) => e.ev !== "read_requested" && e.ev !== "read_completed" && e.ev !== "read_terminal").map((e) => e.ev).join(", ");
  if (!OBS_SEQ_BY_KIND[kind].test(names)) notJudgeable ||= `the event order was wrong for this case: ${names}`;
  if (notJudgeable) return { notJudgeable };
  return null;
}

// ------------------------------------------------------------------------------------------------ report

// C2: the sub ids a COMPLETE verdict owes, for this configuration. The report checks every one
// is present exactly once; a scoped run shows the scoped-out ones as SKIP rows instead of
// silence. Deliberately absent: the fixture-owned rules (R2–R5, R22), the MANUAL startup and
// policy rows (R6.startup, R8.over-limit, R19, S5's manual rows, S6) and H3 (through-hops only).
// The connect-deadline probe is its own universe: it walks no exchange, so it owes exactly the
// one row it exists to measure; the claimed manifest's other cases are governed by the schedule
// contract, not by this list.
function mandatoryIds() {
  if (OPT.expectPendingConnect) return [["R9", "R9.connect-timer"]];
  const ids = [
    ["R1", "R1.config"], ["R1", "R1.parameters"], ["R1", "R1.abort"], ["R1", "R1.visualizations"],
    ["R6", "R6.headers"], ["R6", "R6.bodies"], ["R7", "R7.closed-set"],
    ["R8", "R8.at-limit-declared"], ["R8", "R8.at-limit-chunked"],
    ["R9", "R9.redirect"], ["R9", "R9.no-headers"], ["R9", "R9.port-closed"],
    ["R10", "R10.non-stream-total"], ["R10", "R10.stream-idle"], ["R10", "R10.idle-reset"],
    ["R11", "R11.statuses"],
    ["R12", "R12.pass-headers"], ["R12", "R12.set-headers"], ["R12", "R12.forbidden-absent"],
    ["R13", "R13.stream-hash"], ["R14", "R14.headers-first"], ["R14", "R14.frame-latency"],
    ["R15", "R15.report"], ["R16", "R16"], ["R16", "R16.heartbeat-arrival"],
    ["R17", "R17.upstream-break"], ["R17", "R17.normal-end"],
    ["R18", "R18.backpressure"], ["R18", "R18.ordered-completion"],
    ["R20", "R20.error-passage"], ["R21", "R21.envelope-passive"], ["R23", "R23.abort-open-stream"],
    ["R24", "R24.log-hygiene"],
  ];
  if (filesOn) ids.push(["S2", "S2.allowed-paths"], ["S3", "S3.file-headers"], ["S4", "S4.conditional"], ["S4", "S4.upstream-404"], ["S5", "S5.completeness"]);
  if (OPT.origin) ids.push(["R25", "R25.preflight"], ["R25", "R25.real-answers"], ["R25", "R25.wildcard-credentials"]);
  if (PROFILE === "full") ids.push(["R9", "R9.tls"], ["R9", "R9.connect-timer"]); // C2 (r4 review, round 5): the full profile owes the connect row a verdict too — it records honestly as UNVERIFIED without the probe, and the central did-not-pass loop derives its reason, not an ad hoc string
  // The observation-gated rows: without --observations these rows honestly record UNVERIFIED
  // (and each carries its own incomplete reason), so they are not owed here — a run that DID
  // claim the observation round owes them, and owes them a PASS. S5.pause-resume observes the
  // FILE transfer's writer pauses, so it is owed only when this relay hosts the files at all;
  // a files-off relay cannot run it (a manifest that still promised it is the schedule
  // contract's complaint, not a hole in this run).
  if (obsActive) ids.push(["R18", "R18.release"], ["R18", "R18.retained"]);
  if (obsActive && filesOn) ids.push(["S5", "S5.pause-resume"]);
  return ids;
}

// The report. opts.complete is set by the one call at the end of main(): only a run that walked
// every exchange may synthesize its missing mandatory rows. The 401 early exit is partial by
// design and its own reason already says so; the connect-deadline probe instead FINISHED its
// universe, so its call passes opts.probeUniverse and the same inventory applies to the one
// row that universe owes.
function report(opts) {
  const complete = !!(opts && opts.complete);
  const probeUniverse = !!(opts && opts.probeUniverse);
  // #1124: the end user's id is fixture-owned too — the tool sends none and judges none (the owner's
  // amendment to #1121). The row is recorded HERE, the one point every report passes (the 401 early
  // stop, the connect-deadline probe and the complete walk), so no exit prints a report without it.
  sub("R7", "R7.end-user", "MANUAL", "on every one of the four routes the relay sends the signed-in person's own id, taken from its own sign-in record — never anything the browser sent, and none when nobody is signed in; this tool sends no end user's id and did not check this — each relay's own tests do: for the Node example modules/web/src/test/js/dashboard-proxy.test.mjs, for the Spring example examples/dashboard-relay-spring/src/test/kotlin/com/example/dashboardrelay/EndUserIdentityTest.kt; for another relay, that relay's own tests or a person");
  const wanted = ONLY_WANTED;
  if (wanted) incompleteReason(`partial run (--only ${wanted.join(",")})`);
  if (OPT.throughHops) incompleteReason("partial run (--through-hops: only the hop-relevant exchanges ran)");

  // C2: the report's own integrity, checked centrally so no region can quietly opt out. A
  // duplicate is a checker bug — it says so and the run can no longer exit 0. An outcome
  // outside the five the report defines is one too: a row nobody can present honestly.
  const seen = new Map();
  for (const s of subs) seen.set(s.id, (seen.get(s.id) || 0) + 1);
  for (const [id, n] of seen) {
    if (n > 1) incompleteReason(`internal: ${id} was recorded ${n} times — a checker bug, please report it`);
  }
  const VALID_STATUSES = ["PASS", "FAIL", "MANUAL", "SKIP", "UNVERIFIED"];
  for (const s of subs) {
    if (!VALID_STATUSES.includes(s.status)) {
      incompleteReason(`${s.id} recorded an invalid outcome (${s.status}) — a checker bug, please report it`);
    }
  }
  if (complete || probeUniverse) {
    // C2: every mandatory id exactly once, recorded under the rule it belongs to, and passing.
    // A missing id whose exchange ran is a row the checker owes: it is synthesized as a SKIP
    // and the verdict refuses to be complete. A sub only a wider run would judge is scoped
    // out instead — a partial run is honest about its scope, not about a bug.
    const why = OPT.throughHops ? "--through-hops: only the hop-relevant exchanges ran" : "--only";
    for (const [rule, id] of mandatoryIds()) {
      if (seen.has(id)) continue;
      // Synthesized rows go straight into subs, not through sub(): sub() is the regions'
      // recording path — the bug this row exists for is a region that never called it, so
      // the report's own inventory must not depend on that path recording for it.
      if ((wanted && !wanted.includes(rule)) || OPT.throughHops) {
        subs.push({ rule, id, status: "SKIP", text: `scoped out of this run (${why})` });
      } else {
        subs.push({ rule, id, status: "SKIP", text: "this mandatory subcheck never ran — the checker owes it; please report" });
        incompleteReason(`${id} never ran (a complete verdict requires it)`);
      }
    }
    const owed = new Map(mandatoryIds().map(([rule, id]) => [id, rule]));
    for (const s of subs) {
      if (owed.has(s.id) && owed.get(s.id) !== s.rule) {
        incompleteReason(`internal: ${s.id} was recorded under rule ${s.rule} — a checker bug, please report it`);
      }
    }
    // C2: a mandatory row that recorded but did not pass cannot carry a complete verdict —
    // the rows a run owes must sit at PASS; anything else they have to say is already a FAIL
    // line or an incomplete reason of their own, and this says the verdict is not complete.
    // A SKIP row whose rule is OUT of this run's scope is the region honestly saying "not in
    // my scope" (the partial-run reason already carries that), and an invalid outcome is
    // already reported as an internal bug above — neither is re-counted here. A SKIP on a
    // rule this run DID judge is a refused verdict like any other.
    for (const id of owed.keys()) {
      if (!seen.has(id)) continue; // the synthesized rows above carry their own reasons
      const row = subs.find((s) => s.id === id);
      if (row.status === "PASS") continue;
      if (!VALID_STATUSES.includes(row.status)) continue;
      if (row.status === "SKIP" && ((wanted && !wanted.includes(row.rule)) || OPT.throughHops)) continue;
      incompleteReason(`${id} did not pass (${row.status}) — a complete verdict requires it`);
    }
    if (PROFILE === "full" && !wanted && !OPT.throughHops && !signIn && !OPT.signInCookie) {
      incompleteReason("the full profile requires a sign-in (D3): without one, who is calling is nobody — run with --sign-in-header or --sign-in-cookie");
    }
  }
  const rules = RULE_ORDER.filter((r) => (!wanted || wanted.includes(r)) || subs.some((s) => s.rule === r));

  const out = [];
  let counts = { PASS: 0, FAIL: 0, MANUAL: 0, SKIP: 0 };
  // C5: a rule's row verdict is computed ONCE, here, and the human row and the JSON's
  // rules[].status both take it — the two presentations of one run can never disagree (the
  // round-5 h3-json-aggregate counterexample: the row said MANUAL while the JSON said PASS).
  // The H3 row IS the verdict — a hop verdict is a person's judgment (or a failure), never an
  // automatic PASS. The heartbeat-arrival evidence under the row must not lift it to PASS, so
  // the row takes the verdict sub's own status. Mirrors the R19 special case.
  const ruleVerdict = (rule) => {
    const h3Row = rule === "H3" ? subs.find((s) => s.rule === rule && s.id === "H3") : null;
    return h3Row ? h3Row.status : aggregate(rule);
  };
  for (const rule of rules) {
    const rowStatus = ruleVerdict(rule);
    if (rowStatus === "—") continue;
    const mine = subs.filter((s) => s.rule === rule);
    if (counts[rowStatus] !== undefined) counts[rowStatus] += 1;
    if (rule === "R19") {
      // the exact-sentence rule (the brief's print format): MANUAL R19 (served N of 20 together) …
      const s = mine[0];
      out.push(`${s.status} ${rule} ${s.text}`);
      continue;
    }
    if (rule === "H3") {
      out.push(`${rowStatus} H3`);
      for (const s of mine) out.push(`  ${s.status} ${s.id} ${s.text}`);
      continue;
    }
    out.push(`${rowStatus} ${rule}`);
    for (const s of mine) out.push(`  ${s.status} ${s.id} ${s.text}`);
  }

  const failed = subs.filter((s) => (wanted ? wanted.includes(s.rule) : true) && s.status === "FAIL");
  // UNVERIFIED subs (R18.retained, S5.pause-resume) each add an incomplete reason as they are
  // recorded, so the exit verdict needs only the FAILs and the incomplete list.
  const verdict = failed.length === 0 && incomplete.length === 0
    ? `RESULT: ${counts.PASS} rules PASS, 0 FAIL, ${counts.MANUAL} MANUAL (the fixture's rejection and access checks), ${counts.SKIP} SKIP — the relay passed every transport check this tool can see; the MANUAL lines are the fixture's and the person's to hold`
    : `RESULT: ${counts.PASS} rules PASS, ${counts.FAIL} FAIL, ${counts.MANUAL} MANUAL, ${counts.SKIP} SKIP — INCOMPLETE: ${[...new Set([...failed.map((f) => `${f.id}: ${f.text}`), ...incomplete])].join("; ")}`;
  const exitCode = failed.length === 0 && incomplete.length === 0 ? 0 : 1;

  if (OPT.json) {
    console.log(JSON.stringify({
      tool: "dashboard-relay-check", profile: PROFILE, relay: OPT.relay, base_path: OPT.basePath,
      partial: !!(wanted || OPT.throughHops), exit_code: exitCode,
      // ruleVerdict, not aggregate: the JSON's rule status must equal the row the human page
      // printed for the same rule — a machine reading must not report a PASS the page never
      // showed (the round-5 h3-json-aggregate counterexample).
      rules: rules.map((rule) => ({ rule, status: ruleVerdict(rule), subchecks: subs.filter((s) => s.rule === rule).map((s) => ({ id: s.id, status: s.status, text: s.text })) })),
      incomplete_reasons: incomplete,
    }, null, 2));
  } else {
    console.log(out.join("\n"));
    console.log(verdict);
  }
  if (standInChild) { try { standInChild.kill("SIGTERM"); } catch { /* gone */ } }
  stopPendingFixture();
  process.exit(exitCode);
}

// ------------------------------------------------------------------------------------------------- setup

function printSetup() {
  // --print-setup --observations DIR --relay-build HEX: lay out an instrumented run. The
  // manifest is the claim ticket — written once, claimed once by the check run that follows.
  if (OPT.observations) {
    if (!OPT.relayBuild) usage("--print-setup --observations also needs --relay-build <sha256>");
    try { fs.mkdirSync(OPT.observations, { recursive: true }); } catch (e) { usage(`could not create ${OPT.observations}: ${e.message}`); }
    for (const name of ["manifest.json", "manifest.claimed.json"]) {
      if (fs.existsSync(path.join(OPT.observations, name))) {
        usage(`${path.join(OPT.observations, name)} already exists — a run is set up or unfinished; move the directory away to start a fresh one`);
      }
    }
    const manifest = {
      schema_version: 1,
      run_id: crypto.randomUUID(),
      expected_build: OPT.relayBuild,
      created_at: new Date().toISOString(),
      status: "new",
      schedule: [{ case: "R18.retained" }, { case: "R18.release" }, { case: "S5.pause-resume" }],
    };
    fs.writeFileSync(path.join(OPT.observations, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
    console.log(`dashboard relay check — instrumented-run setup

1. Start your instrumented relay with the observation dir and this run id:
     RELAY_OBSERVATIONS=${OPT.observations} RELAY_RUN_ID=${manifest.run_id} <your relay's start line>

2. Run the check against it:
     node examples/dashboard-relay-check/check.mjs --relay http://127.0.0.1:8080 \\
         --observations ${OPT.observations} --relay-build ${OPT.relayBuild} [your usual options]

The manifest this wrote (manifest.json) is claimed once, by that run; the schedule it declares
is R18.retained, R18.release and S5.pause-resume, and the run reports any case that never ran.`);
    process.exit(0);
  }
  console.log(`dashboard relay check — setup

1. Point your relay at the stand-in. The tool starts the stand-in itself when you run a check;
   your relay's upstream (the Datapipelines address) must be:
     http://127.0.0.1:${OPT.standInPort}
   (start it by hand only for your own wiring: RELAY_CHECK_PROFILE=full node examples/dashboard-relay-check/stand-in.mjs --port ${OPT.standInPort})

2. Give your relay this fake key (fake on purpose: it must never appear in an answer or a log):
     ${FAKE_KEY}

3. Configure your relay's sign-in and allow-list as you normally would, and — to check the
   client's files — serve them under the same base path (the reference: RELAY_CLIENT_FILES=on).

4. Run the check:
     node examples/dashboard-relay-check/check.mjs --relay http://127.0.0.1:8080 \\
         [--base-path /your/base] --sign-in-header 'X-Example-User: person-1' [--log your-relay.log] \\
         [--origin https://your-page.example] [--slow] [--json]
   (the end user's id your relay sends is not checked here: R7.end-user is MANUAL — your relay's
   own tests hold it; see the README's section on the end user's id)

5. Three subchecks are invisible from the browser side and need more than the run above:
   - the relay's TLS handshake and dial timer upstream (R9.tls, R9.connect-timer): run the check
     with --observations <dir> --relay-build <sha256> against an instrumented relay (set that up
     with --print-setup --observations <dir> --relay-build <sha256>), or point your relay at a
     TLS stand-in (the tool starts one with --stand-in-tls-cert <pem> --stand-in-tls-key <pem>;
     your relay then needs DP_BASE_URL=https://127.0.0.1:${OPT.standInPort} and to trust the certificate);
   - the connect ceiling itself: point your relay at an address that never answers (a black hole,
     not a closed port) and run with --expect-pending-connect;
   - the backpressure bound (R18.retained) and the file's pause-resume (S5.pause-resume): the
     instrumented round above covers them.

The dashboard ids the tool will ask for (each with a fixed behavior):
  main answer and 20-frame stream: ${ID.main}
  statuses 400 403 404 409 429 500: ${STATUS_IDS.join(" ")}
  streams: headers-delay ${ID.headersDelay}, silent ${ID.silent}, destroy ${ID.destroy}, end ${ID.end},
           heartbeat ${ID.heartbeat}, big 48 MiB ${ID.big}, long ${ID.long}, hop heartbeat ${ID.hopHeartbeat}
  upstream timing: redirect ${ID.redirect}, no-headers ${ID.noHeaders}, trickle ${ID.trickle}, idle-reset ${ID.idleReset}
  twenty held together: ${ID.r19[0]} .. ${ID.r19[19]}
  pending-connect probe (--expect-pending-connect): one fresh v4 UUID per run (allow '*' on the test relay)
The client's files the tool will ask for: /js/datapipelines.js, /css/datapipelines.css,
  /css/datapipelines-theme-dark.css, /vendor/fonts/inter/inter-regular.woff2
The S5 pause-evidence fixture (only the instrumented exchange asks for it): /vendor/fonts/relay-check/pause-evidence.bin
  (16 MiB — an answer that cannot fit the kernel path between the relay and a stopped reader, so
  the blocked read produces a real write-side pause; font-pattern because it is the only allowed
  client-file shape with free segments)

Profiles: RELAY_CHECK_PROFILE=fast (about 10 s, for the self-test) or full (the default). Without
--slow the full profile skips the four 60-second checks (a quick but incomplete run); with --slow
they run and the round takes about 4 minutes.`);
  process.exit(0);
}

if (OPT.printSetup) printSetup();
main().catch((e) => {
  console.error(`dashboard-relay-check: ${e.stack || e.message}`);
  const last = subs.length ? subs[subs.length - 1] : null;
  console.error(`dashboard-relay-check: got as far as ${last ? last.id : "the probe"} before failing`);
  if (standInChild && standInChild.exitCode !== null) {
    console.error(`dashboard-relay-check: the stand-in exited with code ${standInChild.exitCode}: ${standInErr.slice(-2000) || "(no stderr)"}`);
  } else if (standInErr) {
    console.error(`dashboard-relay-check: stand-in stderr so far: ${standInErr.slice(-2000)}`);
  }
  if (standInChild) { try { standInChild.kill("SIGKILL"); } catch { /* gone */ } }
  stopPendingFixture();
  process.exit(2);
});
