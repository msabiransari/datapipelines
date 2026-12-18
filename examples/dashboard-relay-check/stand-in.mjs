#!/usr/bin/env node
// The stand-in of the dashboard relay checking tool (issue #1121; see README.md in this
// directory). It plays the Datapipelines backend for the four runtime routes, with one fixed
// behavior per dashboard id, and serves the client's public files. A second listener records
// where a redirect must never land. A control listener lets the driver read every recorded
// request and answer, stop and restart the main listener, swap the main listener onto the
// untrusted TLS pair for one exchange, and watch live stream state.
//
// The driver (check.mjs) always spawns this script itself; a team never runs it by hand. The
// self-test (dashboard-relay-check.test.mjs) also spawns it directly for the scenarios where the
// driver is not the spawner: the fixture rejection cases and the untrusted-TLS rejection. The
// dashboard ids, the fake key and the byte pattern below are duplicated in check.mjs on purpose:
// the driver verifies stream and file bytes against its own copy of the pattern, independently
// of anything this script records.
//
// Timings come from RELAY_CHECK_PROFILE (fast | full; default full): the fast profile shrinks
// only the stand-in's own pacing (the body delay, the heartbeat interval, the trickle cadence),
// never the behaviors.
//
// With --tls (plus --tls-cert/--tls-key) the MAIN listener speaks TLS while the control and
// redirect listeners stay plain HTTP: the driver points the relay's DP_BASE_URL at https://…
// and proves the relay dials and verifies TLS upstream (R9). With --tls-untrusted-cert too
// (a certificate the relay was NOT given), the driver can swap the main listener onto that
// pair for one exchange — the untrusted half of R9.tls — and watch the relay refuse it before
// any HTTP byte; what reached the untrusted listener is counted in the /records payload.
// Every per-request record also carries monotonic clock stamps (mono, headersMono,
// lastWriteMono, closedMono) so the driver judges the relay's timer cuts on this process's
// single clock, not on two wall clocks.

import http from "node:http";
import https from "node:https";
import crypto from "node:crypto";
import fs from "node:fs";

// ----------------------------------------------------------------------------------------- settings

const args = process.argv.slice(2);
function argValue(name, fallback) {
  const i = args.indexOf(name);
  if (i === -1) return fallback;
  const v = args[i + 1];
  if (v === undefined || v.startsWith("--")) { console.error(`stand-in: ${name} needs a value`); process.exit(2); }
  return v;
}
const PORT = Number(argValue("--port", "18473"));
const HOST = argValue("--host", "127.0.0.1");
const CONTROL_PORT = Number(argValue("--control-port", "0"));
const PROFILE = process.env.RELAY_CHECK_PROFILE === "fast" ? "fast" : "full";
const TLS = args.includes("--tls");
const TLS_CERT = argValue("--tls-cert", null);
const TLS_KEY = argValue("--tls-key", null);
const TLS_UNTRUSTED_CERT = argValue("--tls-untrusted-cert", null);
const TLS_UNTRUSTED_KEY = argValue("--tls-untrusted-key", null);
if (TLS && (!TLS_CERT || !TLS_KEY)) {
  console.error("stand-in: --tls needs --tls-cert and --tls-key");
  process.exit(2);
}
if (TLS_UNTRUSTED_CERT !== null && !TLS) {
  console.error("stand-in: --tls-untrusted-cert needs --tls-cert and --tls-key too");
  process.exit(2);
}
if ((TLS_UNTRUSTED_CERT !== null) !== (TLS_UNTRUSTED_KEY !== null)) {
  console.error("stand-in: --tls-untrusted-cert and --tls-untrusted-key go together");
  process.exit(2);
}

const P = PROFILE === "fast"
  // r19's heartbeat must beat the fast relay's 300 ms silence cut, or all twenty streams are
  // cut before their first comment and the driver reports none served.
  ? { bodyDelayMs: 250, hbMs: 100, trickleMs: 100, trickleCount: 8, r19HbMs: 100, frameMs: 100 }
  : { bodyDelayMs: 500, hbMs: 1000, trickleMs: 20000, trickleCount: 5, r19HbMs: 500, frameMs: 100 };

// The ids the driver asks for (printed by `check.mjs --print-setup`). Any other id gets the
// main behavior, so a driver round with a fresh id still answers.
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
const FAKE_KEY = "relay-check-fake-key";

// The deterministic byte pattern (duplicated in check.mjs): a xorshift32 stream seeded per
// 64 KiB chunk, so any range of the big stream or the 3 MiB file can be regenerated and
// compared byte for byte by the driver, independently of this script.
const CHUNK = 64 * 1024;
const BIG_TOTAL = 48 * 1024 * 1024;
const JS_SIZE = 3 * 1024 * 1024;
function chunkBytes(index, size) {
  const buf = Buffer.allocUnsafe(size);
  let s = (0x9e3779b9 ^ ((index + 1) * 2654435761)) >>> 0;
  const next = () => { s ^= s << 13; s >>>= 0; s ^= s >>> 17; s ^= s << 5; s >>>= 0; return s; };
  for (let i = 0; i + 4 <= size; i += 4) buf.writeUInt32BE(next(), i);
  for (let i = size - (size % 4); i < size; i++) buf[i] = next() & 0xff;
  return buf;
}
function patternBody(index, size) {
  // The actual bytes of the pattern, rebuilt chunk by chunk. The 3 MiB file is generated once
  // and cached; the driver regenerates the same bytes from its own copy of this generator.
  const parts = [];
  for (let off = 0; off < size; off += CHUNK) parts.push(chunkBytes(index + off / CHUNK, Math.min(CHUNK, size - off)));
  return Buffer.concat(parts);
}
let jsBodyCache = null;

// S5's pause evidence (see serveFile): an answer that cannot fit the kernel path between the
// relay and a stopped reader — the socket's send buffer plus the receive buffer, a few MiB
// even fully autotuned (~4-5 MiB measured on loopback under TLS pacing, where a 3 MiB asset
// fits the path whole and the writer never pauses). 16 MiB crosses it with ~4x margin while
// still fitting the fast self-test's 300 ms whole-answer deadline — the body is generated
// once here, at startup, so the answer's clock pays only the transfer, never the generation.
const PAUSE_EVIDENCE_BYTES = 16 * 1024 * 1024;
const PAUSE_EVIDENCE_BODY = patternBody(0, PAUSE_EVIDENCE_BYTES);

// ---------------------------------------------------------------------------------------- recording

// One record per request, pushed when the request arrives and updated as it progresses. The
// driver polls GET /records?id=<id>&since=<seq>. Never the key (the stand-in does not check one).
// The mono* fields are performance.now() stamps on THIS process's monotonic clock — the driver
// measures the relay's timer cuts as differences between them, never across processes:
// acceptMono marks TCP accept (dial start for R10's dial-inclusive answer deadline), connMono
// marks usable connection completion (post-TLS secureConnection for R9's headers deadline), and
// mono marks HTTP request header arrival (onRequest). Both socket stamps are consumed on the
// socket's very first HTTP request (even an unrecorded 404) so keep-alive reuse never inherits one.
const records = [];
let recSeq = 0;
const hrMs = () => Number(process.hrtime.bigint()) / 1e6;
function newRecord(req, id) {
  const nowMono = performance.now();
  const nowHr = hrMs();
  const acceptMono = typeof req.relayCheckAcceptMono === "number" ? req.relayCheckAcceptMono : nowMono;
  const acceptHr = typeof req.relayCheckAcceptHr === "number" ? req.relayCheckAcceptHr : nowHr;
  const connMono = typeof req.relayCheckConnMono === "number" ? req.relayCheckConnMono : nowMono;
  const rec = {
    seq: ++recSeq, id, ts: Date.now(), mono: nowMono, acceptMono, acceptHr, connMono, reqHr: nowHr,
    headersMono: null, lastWriteMono: null, closedMono: null, closedHr: null,
    trickleTokens: null, trickleWriteHrs: null,
    tsEnd: null, method: req.method, path: req.url,
    headers: { ...req.headers }, bodyLen: 0, bodySha: null, answerStatus: null,
    answerHeaders: null, answerBody: null, sentBytes: 0, sentSha: null, drainWaits: 0,
    completed: false, upstreamEnded: false, closedAt: null, closeKind: null,
    // #1154: which listener served the request — true only for the untrusted window's own listener, so the checker
    // can tell a request that reached the certificate the relay must refuse from one the trusted listener served
    untrusted: req.relayCheckUntrusted === true,
  };
  records.push(rec);
  return rec;
}
function readBody(req, rec, onDone) {
  const chunks = [];
  let len = 0;
  const hash = crypto.createHash("sha256");
  req.on("data", (c) => {
    chunks.push(c); len += c.length; hash.update(c);
    if (len <= 65536) { /* keep the head for the envelope comparisons */ }
  });
  req.on("end", () => {
    rec.bodyLen = len;
    rec.bodySha = hash.digest("hex");
    rec.bodyHead = Buffer.concat(chunks).subarray(0, 65536);
    onDone();
  });
}

// Every live socket of the main listener, so stop-main can make the port refuse connections.
const liveSockets = new Set();

// ----------------------------------------------------------------------------------- route handling

function onRequest(req, res) {
  const sock = req.socket;
  if (sock && !sock.relayCheckStampsConsumed) {
    sock.relayCheckStampsConsumed = true;
    if (typeof sock.relayCheckAcceptMono === "number") req.relayCheckAcceptMono = sock.relayCheckAcceptMono;
    if (typeof sock.relayCheckAcceptHr === "number") req.relayCheckAcceptHr = sock.relayCheckAcceptHr;
    if (typeof sock.relayCheckConnMono === "number") req.relayCheckConnMono = sock.relayCheckConnMono;
  }
  const path = (req.url || "").split("?")[0];
  let m = null;
  let route = null;
  if ((m = path.match(/^\/api\/v1\/dashboards\/([^/]+)\/runtime\/config$/))) route = { name: "config", id: m[1] };
  else if ((m = path.match(/^\/api\/v1\/dashboards\/([^/]+)\/runtime\/parameters$/))) route = { name: "parameters", id: m[1] };
  else if ((m = path.match(/^\/api\/v1\/dashboards\/([^/]+)\/runtime\/visualizations$/))) route = { name: "visualizations", id: m[1] };
  else if ((m = path.match(/^\/api\/v1\/dashboards\/([^/]+)\/runtime\/refreshes\/([^/]+)\/abort$/))) route = { name: "abort", id: m[1], refresh: m[2] };

  if (route) {
    const rec = newRecord(req, route.id);
    wireClose(res, rec);
    readBody(req, rec, () => serveApi(req, res, rec, route));
    return;
  }
  if (isClientFile(path)) {
    const rec = newRecord(req, "file");
    wireClose(res, rec);
    if (req.method === "POST" || req.method === "PUT" || req.method === "DELETE") { res.writeHead(405); res.end(); return; }
    serveFile(req, res, rec, path);
    return;
  }
  res.writeHead(404, { "content-type": "application/json" });
  res.end(JSON.stringify({ error: "stand-in: unknown path" }));
}

// Plain HTTP by default; with --tls the main listener speaks TLS (the control and redirect
// listeners stay plain HTTP — the driver talks to them itself, over 127.0.0.1).
const server = TLS
  ? https.createServer({ cert: fs.readFileSync(TLS_CERT), key: fs.readFileSync(TLS_KEY) }, onRequest)
  : http.createServer(onRequest);

// The untrusted window (R9.tls's second half): while it is open the main port presents the
// UNTRUSTED pair — a certificate the relay was NOT given — so the driver can watch the relay
// refuse the handshake before any HTTP byte; "tls-restore" brings the trusted listener back on
// the same port. The stats count what actually reached the untrusted listener, so the driver
// can tell a refused handshake (a client error, no HTTP) from a verified one (a completed
// handshake, maybe HTTP) and from a dial that never arrived inside the window. A swap on the
// listener (not SNI-based certificate selection) is the only mechanism that works here: the
// relay dials 127.0.0.1 by IP, and IP-literal dials send no SNI. A request that does reach the
// untrusted listener is marked before it is recorded (#1154): its record says which listener served
// it, so the driver binds the driven exchange from what the fixture itself observed.
const untrustedStats = { tlsErrors: 0, handshakes: 0, requests: 0 };
let untrustedServer = null;
function untrustedOnRequest(req, res) {
  untrustedStats.requests++;
  req.relayCheckUntrusted = true; // read by newRecord (#1154)
  onRequest(req, res);
}
function wireUntracked(serverLike, isTls = false) {
  const pendingAcceptByPeer = new Map();
  serverLike.on("connection", (rawSock) => {
    const now = performance.now();
    const nowHr = hrMs();
    rawSock.relayCheckAcceptMono = now;
    rawSock.relayCheckAcceptHr = nowHr;
    const peerKey = isTls && rawSock.remoteAddress && rawSock.remotePort
      ? `${rawSock.remoteAddress}:${rawSock.remotePort}`
      : null;
    if (peerKey) pendingAcceptByPeer.set(peerKey, { mono: now, hr: nowHr });
    if (!isTls) rawSock.relayCheckConnMono = now;
    liveSockets.add(rawSock);
    rawSock.on("close", () => {
      liveSockets.delete(rawSock);
      if (peerKey) pendingAcceptByPeer.delete(peerKey);
    });
  });
  if (isTls) {
    serverLike.on("secureConnection", (tlsSock) => {
      const peerKey = tlsSock.remoteAddress && tlsSock.remotePort
        ? `${tlsSock.remoteAddress}:${tlsSock.remotePort}`
        : null;
      const entry = peerKey ? pendingAcceptByPeer.get(peerKey) : undefined;
      if (peerKey) pendingAcceptByPeer.delete(peerKey);
      const acceptedMono = entry ? entry.mono : (tlsSock._parent && tlsSock._parent.relayCheckAcceptMono);
      const acceptedHr = entry ? entry.hr : (tlsSock._parent && tlsSock._parent.relayCheckAcceptHr);
      if (typeof acceptedMono === "number") tlsSock.relayCheckAcceptMono = acceptedMono;
      if (typeof acceptedHr === "number") tlsSock.relayCheckAcceptHr = acceptedHr;
      tlsSock.relayCheckConnMono = performance.now();
    });
  }
}
function openUntrustedWindow(res) {
  for (const s of liveSockets) s.destroy();
  liveSockets.clear();
  server.close(() => {
    untrustedServer = https.createServer(
      { cert: fs.readFileSync(TLS_UNTRUSTED_CERT), key: fs.readFileSync(TLS_UNTRUSTED_KEY) },
      untrustedOnRequest,
    );
    wireUntracked(untrustedServer, true);
    untrustedServer.on("secureConnection", () => { untrustedStats.handshakes++; });
    untrustedServer.on("tlsClientError", () => { untrustedStats.tlsErrors++; });
    untrustedServer.listen(PORT, HOST, () => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end('{"ok":true}');
    });
  });
}
function closeUntrustedWindow(res) {
  if (!untrustedServer) {
    res.writeHead(200, { "content-type": "application/json" });
    res.end('{"ok":true}');
    return;
  }
  const was = untrustedServer;
  untrustedServer = null;
  for (const s of liveSockets) s.destroy();
  liveSockets.clear();
  was.close(() => {
    server.listen(PORT, HOST, () => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end('{"ok":true}');
    });
  });
}
function wireClose(res, rec) {
  res.on("close", () => {
    rec.tsEnd = Date.now();
    rec.closedMono = performance.now();
    rec.closedHr = hrMs();
    rec.closedAt = rec.closedAt || Date.now();
    rec.closeKind = res.writableEnded ? "ended" : rec.closeKind || "closed";
  });
}

function serveApi(req, res, rec, route) {
  const id = route.id;
  const kind = behaviorOf(id);
  switch (route.name) {
    case "config":
      if (kind === "status") return answerStatus(res, rec, id);
      if (kind === "redirect") return answerRedirect(res, rec);
      return answerJson(res, rec, 200, mainConfig(id), { "dp-correlation-id": "standin-corr-main" });
    case "parameters":
      if (kind === "trickle") return serveTrickle(req, res, rec);
      return answerJson(res, rec, 200, {
        schema_version: "1", dashboard: id, applied: true,
        echo: rec.bodyHead ? rec.bodyHead.toString("utf8").slice(0, 200) : "",
      });
    case "abort":
      return answerJson(res, rec, 200, {
        schema_version: "1", dashboard: id, refresh: route.refresh, aborted: true,
      });
    case "visualizations":
      // R9.no-headers rides a STREAM: only the relay's headers deadline can cut a stream that
      // has not answered yet (the answer deadline arms on the response, the silence limit on
      // the last byte), so no other timer can satisfy the check through this fixture.
      if (kind === "noHeaders") return; // accept, never answer; the relay's header deadline cuts it
      return serveStream(res, rec, kind, id);
  }
}
function behaviorOf(id) {
  if (id === ID.main || id === ID.long) return id === ID.long ? "long" : "main";
  if (id === ID.s400 || id === ID.s403 || id === ID.s404 || id === ID.s409 || id === ID.s429 || id === ID.s500) return "status";
  if (id === ID.headersDelay) return "headersDelay";
  if (id === ID.silent) return "silent";
  if (id === ID.destroy) return "destroy";
  if (id === ID.end) return "end";
  if (id === ID.heartbeat || id === ID.hopHeartbeat) return "heartbeat";
  if (id === ID.big) return "big";
  if (id === ID.redirect) return "redirect";
  if (id === ID.noHeaders) return "noHeaders";
  if (id === ID.trickle) return "trickle";
  if (id === ID.idleReset) return "idleReset";
  if (ID.r19.includes(id)) return "r19";
  return "main"; // any other id gets the friendly behavior
}

function answerJson(res, rec, status, obj, extraHeaders) {
  const body = Buffer.from(JSON.stringify(obj));
  rec.answerStatus = status;
  rec.answerHeaders = { "content-type": "application/json", ...(extraHeaders || {}) };
  rec.answerBody = body.length <= 65536 ? body.toString("base64") : null;
  rec.upstreamEnded = true;
  res.writeHead(status, rec.answerHeaders);
  res.end(body);
}
function mainConfig(id) {
  return {
    schema_version: "1", dashboard: id,
    parameters: { region: { control: "dropdown", values: ["north", "south"] } },
    visualizations: { chart: { family: "bar", input: "sales" } },
  };
}
function answerStatus(res, rec, id) {
  const n = id.slice(-2);
  const status = { 10: 400, 11: 403, 12: 404, 13: 409, 14: 429, 15: 500 }[n];
  const code = { 400: "bad_input", 403: "forbidden", 404: "not_found", 409: "conflict", 429: "too_many", 500: "internal" }[status];
  // The product's error envelope, in full: numeric top-level schema_version, top-level
  // correlation_id, and every error member. The driver structurally compares what the browser
  // received against this record (R20), so a relay that drops or invents a member is caught.
  const envelope = {
    schema_version: 1,
    correlation_id: `00000000-0000-4000-8000-0000000000${n}`,
    error: {
      code, message: `The stand-in answered ${status} on purpose.`,
      details: { marker: `stand-in-status-${n}` },
      user_message: "The stand-in refused this on purpose.",
      doc_url: "https://example.invalid/stand-in",
    },
  };
  answerJson(res, rec, status, envelope, {
    "dp-correlation-id": `standin-corr-${n}`,
    ...(status === 429 ? { "retry-after": "7" } : {}),
  });
}
function answerRedirect(res, rec) {
  const target = `http://${HOST || "127.0.0.1"}:${secondPort}/moved`;
  rec.answerStatus = 302;
  rec.answerHeaders = { "content-type": "text/plain", location: target };
  rec.answerBody = Buffer.from("moved").toString("base64");
  rec.upstreamEnded = true;
  res.writeHead(302, rec.answerHeaders);
  res.end("moved");
}

function serveStream(res, rec, kind, id) {
  rec.answerStatus = 200;
  rec.answerHeaders = { "content-type": "text/event-stream", "dp-correlation-id": "standin-corr-stream" };
  // R13: a running hash of everything this side wrote — frames, split frames, comments — so the
  // driver can compare the bytes the browser received against the bytes the upstream sent.
  const sent = crypto.createHash("sha256");
  const write = (s) => {
    if (res.destroyed) return;
    sent.update(s);
    rec.sentBytes += Buffer.byteLength(s);
    rec.lastWriteMono = performance.now();
    res.write(s);
  };
  const finish = () => { if (!rec.sentSha) rec.sentSha = sent.digest("hex"); };
  res.on("finish", finish);
  res.on("close", () => { finish(); });
  if (kind === "big") return serveBig(res, rec);
  res.writeHead(200, rec.answerHeaders);
  // writeHead only STORES the headers: they reach the wire with the first write/end/flushHeaders.
  // Without this the headers ride with the first body byte (headersDelay loses the headers-first
  // gap) and the silent stream never delivers them at all — the relay's header deadline answers
  // a 504 instead of its silence limit cutting an open stream.
  res.flushHeaders();
  rec.headersMono = performance.now();
  if (kind === "silent") return; // headers, then nothing: the relay's silence limit must cut it
  if (kind === "idleReset") {
    // R10's idle reset: one frame shortly after the headers, then silence. The relay's silence
    // limit must RESTART from that last byte — the driver measures the cut from lastWriteMono,
    // not from headersMono, so a relay whose idle clock never resets fails on the early side.
    setTimeout(() => { write(`data: {"seq":0,"sent_ms":${Date.now()}}\n\n`); }, 100);
    return;
  }
  if (kind === "headersDelay") {
    // Headers at once, first body byte after the profile's delay: the driver checks the browser
    // saw the headers before that byte, not together with it.
    setTimeout(() => { write(`data: {"seq":0,"sent_ms":${Date.now()}}\n\n`); }, P.bodyDelayMs);
    for (let i = 1; i <= 3; i++) {
      setTimeout(() => write(`data: {"seq":${i},"sent_ms":${Date.now()}}\n\n`), P.bodyDelayMs + i * P.frameMs);
    }
    setTimeout(() => { res.end(); rec.upstreamEnded = true; }, P.bodyDelayMs + 4 * P.frameMs);
    return;
  }
  if (kind === "destroy") {
    // Three frames, then the upstream socket breaks: the browser's read must end in an error.
    write(`data: {"seq":0,"sent_ms":${Date.now()}}\n\n`);
    setTimeout(() => write(`data: {"seq":1,"sent_ms":${Date.now()}}\n\n`), 50);
    setTimeout(() => write(`data: {"seq":2,"sent_ms":${Date.now()}}\n\n`), 100);
    setTimeout(() => { rec.closeKind = "destroy"; res.destroy(); }, 150);
    return;
  }
  if (kind === "end") {
    for (let i = 0; i < 5; i++) {
      setTimeout(() => write(`data: {"seq":${i},"sent_ms":${Date.now()}}\n\n`), i * P.frameMs);
    }
    setTimeout(() => { res.end(); rec.upstreamEnded = true; }, 5 * P.frameMs);
    return;
  }
  if (kind === "heartbeat" || kind === "r19") {
    // R16 (and R19): comments keep the stream alive while the driver reads or leaves. The timer
    // lives in this closure, never on the record — the record is serialized verbatim over the
    // control channel, and a live Timeout is a circular structure that would kill this process.
    const interval = kind === "heartbeat" ? P.hbMs : P.r19HbMs;
    if (kind === "r19") write(`data: {"seq":0,"sent_ms":${Date.now()}}\n\n`);
    const timer = setInterval(() => write(": heartbeat\n\n"), interval);
    res.on("close", () => clearInterval(timer));
    return;
  }
  if (kind === "long") {
    for (let i = 0; i < 80; i++) {
      setTimeout(() => write(`data: {"seq":${i},"sent_ms":${Date.now()}}\n\n`), i * P.frameMs);
    }
    setTimeout(() => { res.end(); rec.upstreamEnded = true; }, 80 * P.frameMs);
    return;
  }
  // main: 20 frames at the frame pace, one frame written in two pieces, two frames coalesced
  // into one write, one comment line after frame 5 — the parser must reassemble all of it.
  // sent_ms is stamped at the moment the frame is written, never when its timer is scheduled.
  const frameLine = (seq) => `data: {"seq":${seq},"sent_ms":${Date.now()}}\n\n`;
  for (let i = 0; i < 20; i++) {
    const at = i * P.frameMs;
    setTimeout(() => {
      if (i === 5) {
        const line = frameLine(5);
        const half = Math.floor(line.length / 2);
        write(line.slice(0, half));
        // the comment must follow BOTH pieces: written between the halves it glues onto the
        // open data line and frame 5 is unrecoverable by any SSE-compliant parser.
        setTimeout(() => { write(line.slice(half)); write(": a comment after frame 5\n\n"); }, 25);
      } else if (i === 12) {
        // frame 12 rides with 13's write (see below)
      } else if (i === 13) {
        write(frameLine(12) + frameLine(13));
      } else write(frameLine(i));
    }, at);
  }
  setTimeout(() => { res.end(); rec.upstreamEnded = true; }, 20 * P.frameMs + 50);
}

async function serveBig(res, rec) {
  // R18's controlled source: 48 MiB in 64 KiB chunks of the fixed pattern, written only while
  // the socket takes them (the paused writer); the driver reads the accepted counter while its
  // own reader is blocked. Bounded: it stops at 48 MiB whatever the relay does.
  res.writeHead(200, rec.answerHeaders);
  res.flushHeaders();
  rec.headersMono = performance.now();
  const sent = crypto.createHash("sha256");
  const chunks = BIG_TOTAL / CHUNK;
  for (let i = 0; i < chunks; i++) {
    if (res.destroyed) { rec.sentSha = sent.digest("hex"); return; }
    const buf = chunkBytes(i, CHUNK);
    sent.update(buf);
    rec.sentBytes += buf.length;
    rec.lastWriteMono = performance.now();
    if (!res.write(buf)) {
      rec.drainWaits += 1;
      await new Promise((resolve) => {
        res.once("drain", resolve);
        res.once("close", resolve);
      });
      if (res.destroyed) { rec.sentSha = sent.digest("hex"); return; }
    }
  }
  res.end();
  rec.sentSha = sent.digest("hex");
  rec.completed = true;
  rec.upstreamEnded = true;
}

const TRICKLE_PAD = "x".repeat(999);

function serveTrickle(req, res, rec) {
  // R10's non-stream answer: headers and a first 1 KiB chunk at once, then CSPRNG-authenticated
  // 1 KiB drips (>= 1024 bytes so small-chunk frame-delay plants do not hold them) whose per-chunk
  // monotonic write timestamps stay private to stand-in's control channel until the exchange ends.
  // Because no chunk k can be predicted or traverse the relay after the relay cuts, the last
  // complete authenticated chunk received by the checker establishes an unforgeable, hop-invariant
  // causal lower bound on the relay's actual cutoff time.
  //
  // The drip's clock starts at the request's own stamp, the origin the checker measures that bound
  // from. Around the deadline a line goes out every 2 ms (fast) or 5 ms (full), and every wait, that
  // one included, is a timer: between two lines this process sleeps. A line counts only once the
  // relay and the checker have moved it across two sockets, and on a host with one or two CPUs a
  // drip that spins through this window keeps them off the CPU they need. Measured on one CPU
  // (#1320): spinning, the last line to arrive was written as early as 288.79 ms against a 300 ms
  // cut, in 56 rounds; paced by timers, never before 296.36 ms.
  if (req.socket && typeof req.socket.setNoDelay === "function") req.socket.setNoDelay(true);
  if (req.socket && req.socket._parent && typeof req.socket._parent.setNoDelay === "function") {
    req.socket._parent.setNoDelay(true);
  }
  rec.answerStatus = 200;
  rec.answerHeaders = { "content-type": "text/plain" };
  rec.trickleTokens = [];
  rec.trickleWriteHrs = [];
  const sent = crypto.createHash("sha256");
  const startHr = rec.reqHr;
  const totalMs = P.trickleMs * P.trickleCount + 50;
  const fineStartMs = PROFILE === "fast" ? 255 : 59850;
  const fineEndMs = PROFILE === "fast" ? 325 : 60050;
  const ceilingEndMs = PROFILE === "fast" ? 450 : 61050;
  const fineStepMs = PROFILE === "fast" ? 2 : 5;
  const ceilingStepMs = 10;
  const coarseStepMs = PROFILE === "fast" ? 10 : 250;
  let stopped = false;
  let timer = null;
  const stop = () => {
    stopped = true;
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
  };
  const emitChunk = () => {
    if (stopped || res.destroyed || res.writableEnded) return false;
    const idx = rec.trickleTokens.length;
    const tok = crypto.randomBytes(8).toString("hex");
    const line = `${tok}:${String(idx).padStart(6, "0")}:${TRICKLE_PAD}\n`;
    const wHr = hrMs();
    rec.trickleTokens.push(tok);
    rec.trickleWriteHrs.push(wHr);
    sent.update(line);
    rec.sentBytes += 1024;
    rec.lastWriteMono = performance.now();
    res.write(line);
    return wHr;
  };
  res.writeHead(200, rec.answerHeaders);
  rec.headersMono = performance.now();
  emitChunk();
  const scheduleNext = () => {
    if (stopped || res.destroyed || res.writableEnded) return;
    const elapsed = hrMs() - startHr;
    if (elapsed >= totalMs) {
      stop();
      res.end();
      rec.upstreamEnded = true;
      rec.sentSha = sent.digest("hex");
      return;
    }
    const waitMs = elapsed < fineStartMs
      ? Math.max(1, Math.min(coarseStepMs, Math.ceil(fineStartMs - elapsed)))
      : elapsed <= fineEndMs
        ? fineStepMs
        : elapsed <= ceilingEndMs
          ? ceilingStepMs
          : coarseStepMs;
    timer = setTimeout(() => {
      timer = null;
      if (emitChunk() === false) return;
      scheduleNext();
    }, waitMs);
  };
  scheduleNext();
  res.on("close", () => {
    stop();
    if (!rec.sentSha) rec.sentSha = sent.digest("hex");
  });
}

// ---------------------------------------------------------------------------- the client's files (S)

function isClientFile(path) {
  if (path === "/js/datapipelines.js" || path === "/css/datapipelines.css") return true;
  if (/^\/css\/datapipelines-theme-[a-z]{1,40}\.css$/.test(path)) return true;
  if (/^\/vendor\/fonts\/([A-Za-z0-9._-]{1,100})\/([A-Za-z0-9._-]{1,100})$/.test(path)) return true;
  return false;
}
const THEME_BYTES = {
  light: Buffer.from("body{--dp-theme:light}\n"),
  dark: Buffer.from("body{--dp-theme:dark}\n"),
  contrast: Buffer.from("body{--dp-theme:contrast}\n"),
};
const CSS_BYTES = Buffer.from(".dp-dashboard{font-family:inter}\n");
const FONT_BYTES = Buffer.from([0x00, 0x01, 0x00, 0x00, 0xde, 0xad, 0xbe, 0xef].concat(Array(2040).fill(0x41)));

async function serveFile(req, res, rec, path) {
  // S5's pause evidence: an answer that cannot fit any kernel path between the relay and a
  // stopped reader (the socket's send buffer plus the receive buffer — a few MiB even fully
  // autotuned). A realistic 3 MiB asset fits the path whole, so a paused reader never produces
  // the write-side pause the S5 walk must see; this answer cannot fit, so the relay's pump must
  // hit its write high-water mark while the checker holds the read. Served at a font-pattern
  // path because that is the only client-file shape the relay's S2 allowlist leaves with free
  // segments. Written in 64 KiB slices of the startup-built body under the socket's own
  // backpressure, so this fixture never buffers more than one chunk and the answer's clock
  // never pays the pattern's generation.
  if (path === "/vendor/fonts/relay-check/pause-evidence.bin") {
    const h = {
      "content-type": "application/octet-stream", "content-length": String(PAUSE_EVIDENCE_BYTES),
      etag: "stand-in-pause-evidence-etag", "cache-control": "no-cache",
      "set-cookie": "stand-in-session=fixed; Path=/",
    };
    rec.answerStatus = 200;
    rec.answerHeaders = h;
    res.writeHead(200, h);
    if (req.method === "HEAD") { res.end(); rec.upstreamEnded = true; return; }
    const chunks = PAUSE_EVIDENCE_BYTES / CHUNK;
    for (let i = 0; i < chunks; i++) {
      if (res.destroyed) return;
      const buf = PAUSE_EVIDENCE_BODY.subarray(i * CHUNK, (i + 1) * CHUNK);
      rec.sentBytes += buf.length;
      rec.lastWriteMono = performance.now();
      if (!res.write(buf)) {
        rec.drainWaits += 1;
        await new Promise((resolve) => {
          res.once("drain", resolve);
          res.once("close", resolve);
        });
        if (res.destroyed) return;
      }
    }
    res.end();
    rec.completed = true;
    rec.upstreamEnded = true;
    return;
  }
  let body = null;
  let etag = null;
  let cacheControl = "no-cache";
  let contentType = "application/octet-stream";
  if (path === "/js/datapipelines.js") { if (!jsBodyCache) jsBodyCache = patternBody(0, JS_SIZE); body = jsBodyCache; etag = "standin-js-etag"; contentType = "text/javascript"; }
  else if (path === "/css/datapipelines.css") { body = CSS_BYTES; etag = "standin-css-etag"; contentType = "text/css"; }
  else if (path.startsWith("/css/datapipelines-theme-")) {
    const name = path.slice("/css/datapipelines-theme-".length, -4);
    body = THEME_BYTES[name];
    if (body === undefined) { // a shape-valid but unknown theme: the file does not exist
      rec.answerStatus = 404;
      rec.answerHeaders = { "content-type": "text/plain" };
      res.writeHead(404, rec.answerHeaders);
      res.end("no such theme");
      rec.upstreamEnded = true;
      return;
    }
    etag = `standin-theme-${name}-etag`; contentType = "text/css";
  } else {
    const seg = path.split("/"); // /vendor/fonts/{family}/{file}
    const family = seg[3], file = seg[4];
    const ok = family === "inter" && (file === "inter-regular.woff2" || file === "inter-bold.woff2");
    if (!ok) {
      rec.answerStatus = 404;
      rec.answerHeaders = { "content-type": "text/plain" };
      res.writeHead(404, rec.answerHeaders);
      res.end("no such font");
      rec.upstreamEnded = true;
      return;
    }
    body = FONT_BYTES; etag = `standin-font-${file}-etag`; contentType = "font/woff2";
  }
  // S3/S4: the Set-Cookie is here on purpose — it must never reach the browser, and it must
  // never come back as a Cookie on a later file request.
  const headers = {
    "content-type": contentType, "content-length": String(body.length),
    etag, "cache-control": cacheControl, "set-cookie": "stand-in-session=fixed; Path=/",
  };
  const inm = req.headers["if-none-match"];
  const notModified = inm !== undefined && inm === etag;
  rec.answerStatus = notModified ? 304 : 200;
  rec.answerHeaders = headers;
  rec.upstreamEnded = true;
  if (notModified) {
    const h304 = { etag, "cache-control": cacheControl };
    res.writeHead(304, h304);
    res.end();
    return;
  }
  res.writeHead(200, headers);
  if (req.method === "HEAD") { res.end(); return; }
  res.end(body);
}

// --------------------------------------------------------------------------- the redirect listener

// R9's redirect target: it records any call it ever gets. The driver fails the rule if a record
// appears here. Started eagerly on an ephemeral port, so its address is known before any
// redirect scenario runs.
let secondPort = 0;
const secondServer = http.createServer((req, res) => {
  const rec = newRecord(req, "second");
  wireClose(res, rec);
  rec.answerStatus = 200;
  rec.answerHeaders = { "content-type": "text/plain" };
  res.writeHead(200, rec.answerHeaders);
  res.end("the redirect landed here");
});

// ------------------------------------------------------------------------------- the control server

const control = http.createServer((req, res) => {
  if (req.method === "GET" && (req.url || "").startsWith("/records")) {
    const u = new URL(req.url, "http://control");
    const id = u.searchParams.get("id");
    const since = Number(u.searchParams.get("since") || "0");
    const out = records.filter((r) => r.seq > since && (id === null || r.id === id)).map(cloneRec);
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({
      count: records.length, records: out, secondPort,
      untrusted: {
        attempts: untrustedStats.tlsErrors + untrustedStats.handshakes,
        handshakes: untrustedStats.handshakes,
        requests: untrustedStats.requests,
      },
    }));
    return;
  }
  if (req.method === "POST" && (req.url || "") === "/control") {
    let body = "";
    req.on("data", (c) => { body += c; });
    req.on("end", () => {
      let cmd = null;
      try { cmd = JSON.parse(body).cmd; } catch { /* fall through */ }
      if (cmd === "stop-main") {
        server.close();
        for (const s of liveSockets) s.destroy();
        liveSockets.clear();
        res.writeHead(200, { "content-type": "application/json" });
        res.end('{"ok":true}');
        return;
      }
      if (cmd === "start-main") {
        server.listen(PORT, HOST, () => {
          res.writeHead(200, { "content-type": "application/json" });
          res.end('{"ok":true}');
        });
        return;
      }
      if (cmd === "tls-untrusted-once") {
        if (!TLS || !TLS_UNTRUSTED_CERT) {
          res.writeHead(400, { "content-type": "application/json" });
          res.end('{"ok":false,"error":"the stand-in was not started with --tls-untrusted-cert"}');
          return;
        }
        openUntrustedWindow(res);
        return;
      }
      if (cmd === "tls-restore") {
        closeUntrustedWindow(res);
        return;
      }
      res.writeHead(400, { "content-type": "application/json" });
      res.end('{"ok":false,"error":"unknown command"}');
    });
    return;
  }
  res.writeHead(404, { "content-type": "application/json" });
  res.end('{"error":"unknown control path"}');
});
function cloneRec(r) {
  // The wire shape, field by field: only what newRecord and the handlers define. An internal
  // field added to a record later (a timer, a stream handle) can never reach this serialization
  // and crash the control channel — a live Timeout is a circular structure to JSON.stringify.
  const c = {
    seq: r.seq, id: r.id, ts: r.ts, mono: r.mono, acceptMono: r.acceptMono, acceptHr: r.acceptHr,
    connMono: r.connMono, reqHr: r.reqHr,
    headersMono: r.headersMono, untrusted: r.untrusted === true,
    lastWriteMono: r.lastWriteMono, trickleTokens: r.trickleTokens, trickleWriteHrs: r.trickleWriteHrs,
    closedMono: r.closedMono, closedHr: r.closedHr,
    tsEnd: r.tsEnd, method: r.method, path: r.path,
    headers: r.headers, bodyLen: r.bodyLen, bodySha: r.bodySha,
    bodyHead: r.bodyHead ? r.bodyHead.toString("base64") : null,
    answerStatus: r.answerStatus, answerHeaders: r.answerHeaders, answerBody: r.answerBody,
    sentBytes: r.sentBytes, sentSha: r.sentSha, drainWaits: r.drainWaits,
    completed: r.completed, upstreamEnded: r.upstreamEnded, closedAt: r.closedAt, closeKind: r.closeKind,
  };
  return c;
}

wireUntracked(server, TLS);

// --------------------------------------------------------------------------------------------------

server.on("error", (e) => {
  console.error(`stand-in: could not listen on ${HOST}:${PORT}: ${e.code}`);
  process.exit(1);
});
server.listen(PORT, HOST, () => {
  control.listen(CONTROL_PORT, "127.0.0.1", () => {
    secondServer.listen(0, HOST || "127.0.0.1", () => {
      secondPort = secondServer.address().port;
      const cAddr = control.address();
      const shownHost = HOST === "0.0.0.0" ? "127.0.0.1" : HOST;
      process.stdout.write(
        `dashboard-relay-check stand-in listening on ${shownHost}:${PORT} control 127.0.0.1:${cAddr.port}\n`,
      );
    });
  });
});

for (const sig of ["SIGTERM", "SIGINT"]) {
  process.on(sig, () => {
    for (const s of liveSockets) s.destroy();
    if (untrustedServer) untrustedServer.close();
    server.close(); control.close(); secondServer.close();
    process.exit(0);
  });
}
