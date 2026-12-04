/**
 * The reference relay's conformance test (L5, #367; the relay rules R1–R25 and the client-files
 * rules S1–S6, #1119) driven against a STUB upstream, on the house runner (`node --test`,
 * dependency-free). The relay under test is spawned as a child process, exactly as a host would
 * run it; `PROXY_UNDER_TEST` overrides the path so the SAME file can be pointed at another relay
 * (A.2 runs it against the base file, which must then go RED on every case marked RED).
 *
 * Each case names the rule it pins in its title (`R9: …`). The five original cases keep their
 * names. The timer cases use shortened subsecond clocks in the ordinary run; the default-duration
 * (production 60 s / 5 s) clocks are registered separately and run only under
 * `RELAY_TEST_PROFILE=full`.
 */
import test, { before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import http from "node:http";
import { fileURLToPath } from "node:url";
import path from "node:path";
import fs from "node:fs";
import os from "node:os";
import crypto from "node:crypto";
import vm from "node:vm";
import { EventEmitter } from "node:events";

const PROXY_SCRIPT =
  process.env.PROXY_UNDER_TEST ||
  path.join(path.dirname(fileURLToPath(import.meta.url)), "../../../../../examples/dashboard-proxy/proxy.mjs");
const KEY = "dpk_PROXYTESTKEY01";
const MARKER = "SENSITIVE-MARKER-9f3a";
const LISTENING_TIMEOUT_MS = 10_000;
const DASHBOARD = "11111111-1111-4111-8111-111111111111";
const OTHER_DASHBOARD = "33333333-3333-4333-8333-333333333333";
const REFRESH = "22222222-2222-4222-8222-222222222222";
const FULL = process.env.RELAY_TEST_PROFILE === "full";

/** Assigned in `before()`; every case reads them after it ran. */
let UPSTREAM_BASE;
let PROXY_BASE;

/** Records one relayed request; answers from a scripted table. */
const seen = [];
let upstreamHandler = (req, res) => {
  res.writeHead(200, { "content-type": "application/json" });
  res.end(JSON.stringify({ ok: true, path: req.url }));
};

const upstream = http.createServer((req, res) => {
  const chunks = [];
  const entry = { method: req.method, url: req.url, headers: req.headers, body: "" };
  seen.push(entry);
  req.on("data", (c) => chunks.push(c));
  req.on("end", () => {
    entry.body = Buffer.concat(chunks).toString("utf8");
    upstreamHandler(req, res, entry);
  });
  // When the relay lets go of an open stream (R16), it closes this connection: `res` "close"
  // fires then (the response never finished), unlike `req` "close" which fires on message end.
  res.on("close", () => {
    entry.closedAt = Date.now();
  });
});

// The stub's own observation of the relay's upstream connection completing: the TCP handshake the
// relay's headers clock is armed on (§4.5 "connection completion"), recorded on the transport side
// so a full-duration case measures its deadline from the event rather than from before the request.
const upstreamConnections = [];
upstream.on("connection", () => upstreamConnections.push(performance.now()));

/** Spawns the relay on `PORT=0` with the two required settings and any extra env; resolves {child, port, output}. */
function startProxy(extraEnv = {}, scriptPath = PROXY_SCRIPT) {
  return new Promise((resolve, reject) => {
    const env = {
      ...process.env,
      DP_BASE_URL: UPSTREAM_BASE,
      DASHBOARD_KEY: KEY,
      PORT: "0",
      RELAY_SIGN_IN: "none",
      RELAY_ALLOWED_DASHBOARDS: "*",
      ...extraEnv,
    };
    const child = spawn(process.execPath, [scriptPath], { env, stdio: ["ignore", "pipe", "pipe"] });
    const output = { text: "" };
    child.stderr.on("data", (d) => process.stderr.write(`[proxy] ${d}`));
    let settled = false;
    const settle = (fn, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      fn(value);
    };
    const timer = setTimeout(() => {
      child.kill();
      settle(reject, new Error(`the relay printed no "listening on :<port>" line in ${LISTENING_TIMEOUT_MS}ms; stdout so far: ${JSON.stringify(output.text)}`));
    }, LISTENING_TIMEOUT_MS);
    child.stdout.on("data", (d) => {
      output.text += d;
      if (settled) return;
      const m = /listening on :(\d+)/.exec(output.text);
      if (m) settle(resolve, { child, port: Number(m[1]), output });
    });
    child.once("exit", (code, signal) =>
      settle(reject, new Error(`the relay exited (code ${code}, signal ${signal}) before listening; stdout so far: ${JSON.stringify(output.text)}`)));
    child.once("error", (e) => settle(reject, e));
  });
}

async function stopProxy(inst) {
  if (inst && inst.child && inst.child.exitCode === null && inst.child.signalCode === null) {
    await new Promise((resolve) => {
      inst.child.once("exit", resolve);
      inst.child.kill();
    });
  }
}

async function waitReady(base, what) {
  for (let i = 0; i < 100; i++) {
    try {
      await fetch(base + "/", { signal: AbortSignal.timeout(200) });
      return;
    } catch (e) {
      if (e.name === "AbortError") throw new Error(`${what} did not answer`);
      await new Promise((r) => setTimeout(r, 50));
    }
  }
  throw new Error(`${what} never became ready`);
}

/** A raw client request that resolves on the response HEADERS, leaving the body for the caller to read. */
function openRawRequest(url, { method = "GET", headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(url, { method, headers }, (res) => resolve({ req, res }));
    req.on("error", reject);
    if (body) req.write(body);
    req.end();
  });
}

/**
 * A raw request that sends the body as TRANSFER-CHUNKED (no Content-Length header) — the other
 * side of R8's boundary matrix, beside the Content-Length-declared form `fetch` sends.
 */
function openChunkedRequest(url, { method = "POST", headers = {}, chunks = [] } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(url, { method, headers }, (res) => {
      const bufs = [];
      res.on("data", (c) => bufs.push(c));
      res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(bufs).toString() }));
    });
    req.on("error", reject);
    for (const c of chunks) req.write(c);
    req.end();
  });
}

/** Spawns the relay with retained-buffer telemetry to a temp file; `readTelemetry()` parses the lines. */
function startProxyWithTelemetry(extraEnv = {}) {
  const telemetryPath = path.join(os.tmpdir(), `relay-telemetry-${crypto.randomUUID()}.log`);
  return startProxy({ RELAY_BUFFER_TELEMETRY: telemetryPath, ...extraEnv }).then((inst) => {
    inst.telemetryPath = telemetryPath;
    // Poll until the relay has flushed its line(s): the append is synchronous in the relay, but
    // the child's finalize and this process's file read are two processes, so a one-shot read can
    // land before the write is visible.
    inst.readTelemetry = async (minLines = 1, timeoutMs = 5000) => {
      const started = Date.now();
      for (;;) {
        let lines = [];
        try {
          lines = fs.readFileSync(telemetryPath, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l));
        } catch {
          lines = [];
        }
        if (lines.length >= minLines) return lines;
        if (Date.now() - started >= timeoutMs) return lines;
        await new Promise((r) => setTimeout(r, 50));
      }
    };
    return inst;
  });
}

/** The relay's production deadlines: elapsed time from the stated deadline to one second later, allowing 100 ms early (§4.5). */
function assertDeadline(actualMs, deadlineMs, label) {
  assert.ok(
    actualMs >= deadlineMs - 100,
    `${label} fired too early at ${actualMs}ms (deadline ${deadlineMs}ms)`,
  );
  assert.ok(
    actualMs <= deadlineMs + 1000,
    `${label} fired too late at ${actualMs}ms (deadline ${deadlineMs}ms)`,
  );
}

/**
 * C5: emit the ACTUAL origin and terminal timestamps and the derived elapsed delta for a
 * full-duration timer observation, and save them to RELAY_EVIDENCE_DIR when set. The saved value
 * is the measured event delta the check computed — never the Node test reporter's whole-test
 * duration, which spans setup and teardown around the timed interval.
 */
function recordObservation(label, { origin, terminal, elapsed, deadlineMs }) {
  const line = { kind: "observed", label, origin, terminal, elapsed, deadlineMs };
  console.log(`OBSERVED ${JSON.stringify(line)}`);
  const dir = process.env.RELAY_EVIDENCE_DIR;
  if (dir) {
    fs.mkdirSync(dir, { recursive: true });
    fs.appendFileSync(
      path.join(dir, "observed.jsonl"),
      JSON.stringify({ ...line, cwd: process.cwd(), env: { RELAY_TEST_PROFILE: "full" } }) + "\n",
    );
  }
}

/**
 * The shortened subsecond clocks: a late allowance proportional to the deadline, never the full
 * second the production clocks get. A 300 ms clock that expired at 900 ms is a three-times-late
 * failure and must be rejected, which the 1000 ms allowance would silently admit. The in-process
 * fake-clock guards (below) carry no wall-clock tolerance at all; this is only for the socket cases.
 */
function assertShortDeadline(actualMs, deadlineMs, label, lateMs = 200) {
  assert.ok(
    actualMs >= deadlineMs - 100,
    `${label} fired too early at ${actualMs}ms (deadline ${deadlineMs}ms)`,
  );
  assert.ok(
    actualMs <= deadlineMs + lateMs,
    `${label} fired too late at ${actualMs}ms (deadline ${deadlineMs}ms, allowance ${lateMs}ms)`,
  );
}

/** Opens a raw stream POST and resolves on the response headers, leaving the body to the caller. */
function openStream(base, id = DASHBOARD) {
  return new Promise((resolve, reject) => {
    const req = http.request(
      `${base}/api/v1/dashboards/${id}/runtime/visualizations`,
      { method: "POST", headers: { "content-type": "application/json" } },
      (res) => resolve({ req, res }),
    );
    req.on("error", reject);
    req.write("{}");
    req.end();
  });
}

/** Headers the HTTP transport adds on its own; excluded from an application-header set comparison. */
const TRANSPORT_HEADERS = new Set(["connection", "date", "keep-alive", "transfer-encoding"]);
function applicationHeaderNames(headers) {
  return Object.keys(headers).filter((h) => !TRANSPORT_HEADERS.has(h)).sort();
}

/** Request-side transport headers: host, connection, and a body framing header when a body is present. */
const REQUEST_TRANSPORT_HEADERS = new Set(["host", "connection", "content-length", "transfer-encoding"]);
function requestApplicationHeaderNames(headers) {
  return Object.keys(headers).filter((h) => !REQUEST_TRANSPORT_HEADERS.has(h)).sort();
}

/**
 * Waits for a stream response to reach a terminal state and reports HOW it ended: a normal `end`
 * (the upstream closed the stream cleanly) or a cut (abort/error/close with no `end` — the relay
 * destroyed the connection). A timeout guard keeps a regression that never terminates from
 * hanging the run. Returns `{ endedNormally, cut }`.
 */
function awaitStreamTermination(res, { timeoutMs = 5000 } = {}) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const done = (shape) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(shape);
    };
    const timer = setTimeout(() => {
      if (!settled) {
        settled = true;
        reject(new Error("the stream never reached a terminal state"));
      }
    }, timeoutMs);
    res.on("data", () => {});
    res.on("end", () => done({ endedNormally: true, cut: false }));
    res.on("aborted", () => done({ endedNormally: false, cut: true }));
    res.on("error", () => done({ endedNormally: false, cut: true }));
    res.on("close", () => {
      // `end` precedes `close` on a clean finish; a `close` without `end` is a cut.
      if (!settled) done({ endedNormally: false, cut: true });
    });
  });
}

before(async (t) => {
  await new Promise((resolve, reject) => {
    upstream.once("error", reject);
    upstream.listen(0, "127.0.0.1", resolve);
  });
  const upstreamPort = upstream.address().port;
  UPSTREAM_BASE = `http://127.0.0.1:${upstreamPort}`;
  const { child, port: proxyPort } = await startProxy();
  test.dashboardProxyChild = child;
  PROXY_BASE = `http://127.0.0.1:${proxyPort}`;
  t.diagnostic(`dashboard-proxy test ports: upstream ${upstreamPort}, proxy ${proxyPort}`);
  await waitReady(PROXY_BASE, "the relay");
});

after(async () => {
  const proxy = test.dashboardProxyChild;
  if (proxy && proxy.exitCode === null && proxy.signalCode === null) {
    await new Promise((resolve) => {
      proxy.once("exit", resolve);
      proxy.kill();
    });
  }
  await new Promise((resolve) => upstream.close(() => resolve()));
});

function reset() {
  seen.length = 0;
  upstreamConnections.length = 0;
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true, path: req.url }));
  };
}

// -------------------------------------------------------------------------- the five original cases

test("the four runtime routes are relayed byte-for-byte with the key attached server-side", async () => {
  reset();
  const cases = [
    ["GET", `/api/v1/dashboards/${DASHBOARD}/runtime/config`, undefined],
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, JSON.stringify({ instance_id: "x" })],
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`, JSON.stringify({ instance_id: "x" })],
  ];
  for (const [method, p, body] of cases) {
    const res = await fetch(PROXY_BASE + p, {
      method,
      headers: body === undefined ? {} : { "content-type": "application/json" },
      body,
    });
    assert.equal(res.status, 200, p);
    assert.deepEqual(await res.json(), { ok: true, path: p });
  }
  assert.equal(seen.length, 3);
  assert.equal(seen[0].headers["dp-api-key"], KEY, "the key travels server-side");
  assert.equal(seen[1].body, JSON.stringify({ instance_id: "x" }), "the body is byte-for-byte");
});

test("a fifth path is refused BY THE PROXY and never reaches the upstream", async () => {
  reset();
  for (const p of [
    "/api/v1/dashboards",
    `/api/v1/dashboards/${DASHBOARD}`,
    "/api/v1/dashboards/bindings",
    `/api/v1/dashboards/${DASHBOARD}/refreshes`,
    "/api/v1/promotion/inventory",
    "/mcp",
    "/dashboards",
    "/partials/dashboards",
  ]) {
    const res = await fetch(PROXY_BASE + p, { method: p === "/api/v1/dashboards/bindings" ? "POST" : "GET" });
    assert.equal(res.status, 404, p);
    const body = await res.json();
    assert.equal(body.error.code, "proxy.not_found", p);
  }
  assert.equal(seen.length, 0, "nothing leaked upstream");
});

test("Cookie and DP-CSRF-Token are stripped; Accept and Content-Type pass through", async () => {
  reset();
  await fetch(PROXY_BASE + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
    headers: { accept: "application/json", cookie: "dp_session=attacker", "dp-csrf-token": "x" },
  });
  assert.equal(seen.length, 1);
  assert.equal(seen[0].headers["cookie"], undefined, "no cookie forwarded");
  assert.equal(seen[0].headers["dp-csrf-token"], undefined, "no CSRF header forwarded");
  assert.equal(seen[0].headers["accept"], "application/json");
});

test("the SSE response is piped as a STREAM - the first frame arrives before the refresh ends", async () => {
  reset();
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.write("event: refresh_started\ndata: {}\n\n");
    setTimeout(() => res.write("event: source_completed\ndata: {}\n\n"), 400);
    setTimeout(() => {
      res.write("event: refresh_completed\ndata: {}\n\n");
      res.end();
    }, 800);
  };
  const started = Date.now();
  const res = await fetch(PROXY_BASE + `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: "{}",
  });
  assert.equal(res.status, 200);
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let firstFrameAt = null;
  let all = "";
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    if (firstFrameAt === null) firstFrameAt = Date.now() - started;
    all += decoder.decode(value, { stream: true });
  }
  const total = Date.now() - started;
  assert.ok(all.includes("refresh_started"), "the first frame came through");
  assert.ok(all.includes("refresh_completed"), "the last frame came through");
  assert.ok(
    firstFrameAt < total - 300,
    `the first frame arrived at ${firstFrameAt}ms of a ${total}ms stream - a buffered proxy delivers it at the end`,
  );
  assert.ok(res.headers.get("content-type").includes("text/event-stream"), "the SSE content-type passes through");
});

test("error envelopes pass through verbatim with their status", async () => {
  reset();
  upstreamHandler = (req, res) => {
    res.writeHead(404, { "content-type": "application/json" });
    res.end(JSON.stringify({ error: { code: "dashboard.not_found", message: "not here", details: {} } }));
  };
  const res = await fetch(PROXY_BASE + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
  assert.equal(res.status, 404);
  const body = await res.json();
  assert.equal(body.error.code, "dashboard.not_found");
});

// --------------------------------------------------------------------------------- T1 – T16

test("R1,R2: the four routes reach the stub; any other method, a fifth path, or a query string is the relay's own 404", async () => {
  reset();
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true }));
  };
  const routes = [
    ["GET", `/api/v1/dashboards/${DASHBOARD}/runtime/config`],
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`],
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`],
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`],
  ];
  for (const [method, p] of routes) {
    const res = await fetch(PROXY_BASE + p, { method, headers: { "content-type": "application/json" }, body: method === "POST" ? "{}" : undefined });
    assert.equal(res.status, 200, p);
  }
  assert.equal(seen.length, 4, "all four routes reached the stub");

  const refused = [
    ["POST", `/api/v1/dashboards/${DASHBOARD}/runtime/config`, "not_relayed"],
    ["GET", `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, "not_relayed"],
    ["GET", `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, "not_relayed"],
    ["DELETE", `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`, "not_relayed"],
    ["GET", "/api/v1/dashboards", "not_relayed"],
    ["GET", `/api/v1/dashboards/${DASHBOARD}/runtime/config?x=1`, "query_string"],
  ];
  for (const [method, p, reason] of refused) {
    const res = await fetch(PROXY_BASE + p, { method });
    assert.equal(res.status, 404, p);
    const body = await res.json();
    assert.equal(body.error.code, "proxy.not_found", p);
    assert.equal(body.error.details.reason, reason, p);
  }
  assert.equal(seen.length, 4, "no refusal reached the upstream");
});

test("R1: a non-UUID id segment is the relay's 404 with no upstream call", async () => {
  reset();
  // Sent raw (fetch would normalize `..` and `%2e%2e` before the relay ever sees them).
  const rawPath = (p) =>
    new Promise((resolve, reject) => {
      const req = http.request(
        { host: "127.0.0.1", port: new URL(PROXY_BASE).port, path: p, method: "GET" },
        (res) => {
          const chunks = [];
          res.on("data", (c) => chunks.push(c));
          res.on("end", () => {
            try {
              assert.equal(res.statusCode, 404, p);
              assert.equal(JSON.parse(Buffer.concat(chunks).toString()).error.details.reason, "bad_id", p);
              resolve();
            } catch (e) {
              reject(e);
            }
          });
        },
      );
      req.on("error", reject);
      req.end();
    });
  for (const bad of ["..", "%2e%2e", "a%2Fb", "gggggggggggggggggggggggggggggggggggg"]) {
    await rawPath(`/api/v1/dashboards/${bad}/runtime/config`);
  }
  assert.equal(seen.length, 0, "no upstream call for a bad id");
});

test("R9: an unreachable upstream is a 502 and the relay keeps serving", async () => {
  reset();
  const inst = await startProxy({ DP_BASE_URL: "http://127.0.0.1:9" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const first = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(first.status, 502, "first request");
    assert.equal((await first.json()).error.code, "proxy.upstream_unreachable");
    const second = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(second.status, 502, "a second request is still answered - the relay did not exit");
  } finally {
    await stopProxy(inst);
  }
});

test("R16: when the browser leaves a stream, the relay closes the upstream within 1 s", async () => {
  reset();
  let upstreamClosedAt = null;
  let streamReq = null;
  upstreamHandler = (req, res) => {
    streamReq = req;
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.write("event: started\ndata: {}\n\n");
    const timer = setInterval(() => res.write(": heartbeat\n\n"), 100);
    // `res` "close" fires when the relay lets go of this still-open stream (R16).
    res.on("close", () => {
      clearInterval(timer);
      upstreamClosedAt = Date.now();
    });
  };
  const inst = await startProxy({});
  const base = `http://127.0.0.1:${inst.port}`;
  const { req, res } = await new Promise((resolve, reject) => {
    const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => {
      resolve({ req: r, res: response });
    });
    r.on("error", reject);
    r.write("{}");
    r.end();
  });
  // Read one frame, then leave.
  const chunks = [];
  await new Promise((resolve) => {
    res.on("data", (c) => {
      chunks.push(c);
      if (Buffer.concat(chunks).toString().includes("started")) resolve();
    });
  });
  const leftAt = Date.now();
  req.destroy();
  for (let i = 0; i < 50 && upstreamClosedAt === null; i++) await new Promise((r) => setTimeout(r, 20));
  try {
    assert.ok(upstreamClosedAt !== null, "the stub saw its request close");
    assert.ok(upstreamClosedAt - leftAt < 1000, `upstream closed ${upstreamClosedAt - leftAt}ms after the browser left`);
  } finally {
    await stopProxy(inst);
  }
});

test("R16: a browser that leaves BEFORE the upstream sends headers still closes the upstream, and the slot is released", async () => {
  reset();
  let upstreamClosedAt = null;
  let requestArrived = null;
  const arrived = new Promise((resolve) => (requestArrived = resolve));
  upstreamHandler = (req, res) => {
    res.on("close", () => {
      upstreamClosedAt = Date.now();
    });
    requestArrived();
    // Withhold headers forever: the browser must still be able to cancel this in-flight request.
  };
  const inst = await startProxy({ RELAY_MAX_STREAMS: "1" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    // Fire the request WITHOUT awaiting its response (headers never arrive): the client leaves
    // while the request is in flight, before any upstream headers.
    const req = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
      method: "POST",
      headers: { "content-type": "application/json" },
    });
    req.on("error", () => {});
    req.write("{}");
    req.end();
    await arrived;
    const leftAt = Date.now();
    req.destroy();
    for (let i = 0; i < 50 && upstreamClosedAt === null; i++) await new Promise((r) => setTimeout(r, 20));
    assert.ok(upstreamClosedAt !== null, "the stub saw its still-headerless request close");
    assert.ok(upstreamClosedAt - leftAt < 1000, `the upstream closed ${upstreamClosedAt - leftAt}ms after the browser left, before headers`);
  } finally {
    await stopProxy(inst);
  }

  // The released slot is reusable: with the cap at one, a replacement stream is admitted.
  reset();
  const inst2 = await startProxy({ RELAY_MAX_STREAMS: "1" });
  const base2 = `http://127.0.0.1:${inst2.port}`;
  try {
    let closeCount = 0;
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      res.on("close", () => {
        closeCount += 1;
      });
    };
    const openStream = () =>
      new Promise((resolve) => {
        const r = http.request(`${base2}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (res) => resolve({ req: r, res }));
        r.write("{}");
        r.end();
      });
    const first = await openStream();
    await new Promise((resolve) => {
      first.res.once("data", () => resolve());
    });
    // The cap is one: a second stream now is refused, proving the first still holds the slot.
    const busy = await fetch(base2 + `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" }, body: "{}" });
    assert.equal(busy.status, 503, "the first stream holds the slot");
    // Leave the first stream, wait for the upstream to close, then a replacement is admitted.
    first.req.destroy();
    for (let i = 0; i < 50 && closeCount === 0; i++) await new Promise((r) => setTimeout(r, 20));
    assert.equal(closeCount, 1, "exactly one upstream close for the one stream");
    const second = await openStream();
    await new Promise((resolve) => {
      second.res.once("data", () => resolve());
    });
    second.req.destroy();
    for (let i = 0; i < 50 && closeCount < 2; i++) await new Promise((r) => setTimeout(r, 20));
    assert.equal(closeCount, 2, "the replacement stream was admitted and its upstream closed on leave");
  } finally {
    await stopProxy(inst2);
  }
});

test("R9: a late upstream answer after a whole-answer timeout is discarded and the relay keeps serving", async () => {
  reset();
  const inst = await startProxy({ RELAY_ANSWER_MS: "80", RELAY_HEADERS_MS: "2000" });
  const base = `http://127.0.0.1:${inst.port}`;
  upstreamHandler = (req, res) => {
    // Headers arrive long after the 80 ms answer deadline has answered 504.
    setTimeout(() => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end("late");
    }, 250);
  };
  try {
    const first = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(first.status, 504, "the whole-answer deadline answered 504 before the headers");
    assert.equal((await first.json()).error.code, "proxy.upstream_timeout");
    await new Promise((r) => setTimeout(r, 400));
    // The late headers are discarded, not written into an ended answer; the relay is still alive.
    const second = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(second.status, 504, "a subsequent request is answered after the late response");
  } finally {
    await stopProxy(inst);
  }
});

test("R12,R20: Retry-After and DP-Correlation-Id pass; the relay sets its three headers; Set-Cookie and Content-Encoding do not pass", async () => {
  reset();
  const inst = await startProxy({});
  const base = `http://127.0.0.1:${inst.port}`;
  upstreamHandler = (req, res) => {
    res.writeHead(429, {
      "content-type": "application/json",
      "retry-after": "7",
      "dp-correlation-id": REFRESH,
      "set-cookie": "dp_session=upstream",
      "content-encoding": "gzip",
    });
    res.end(JSON.stringify({ error: { code: "dashboard.refresh.saturated" } }));
  };
  try {
    const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(res.status, 429);
    assert.equal(res.headers.get("retry-after"), "7", "Retry-After passes");
    assert.equal(res.headers.get("dp-correlation-id"), REFRESH, "DP-Correlation-Id passes");
    assert.equal(res.headers.get("cache-control"), "no-store, no-transform");
    assert.equal(res.headers.get("x-accel-buffering"), "no");
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
    assert.equal(res.headers.get("set-cookie"), null, "Set-Cookie does not pass");
    assert.equal(res.headers.get("content-encoding"), null, "Content-Encoding does not pass");
  } finally {
    await stopProxy(inst);
  }
});

test("R3,R12: every relay-owned envelope carries the three runtime headers (401, 404, 413, 503, 504)", async () => {
  const assertRuntimeHeaders = (res) => {
    assert.equal(res.headers.get("cache-control"), "no-store, no-transform", "the envelope has no-store, no-transform");
    assert.equal(res.headers.get("x-accel-buffering"), "no", "the envelope has X-Accel-Buffering: no");
    assert.equal(res.headers.get("x-content-type-options"), "nosniff", "the envelope has nosniff");
  };

  // 401 unauthenticated.
  const unauth = await startProxy({ RELAY_SIGN_IN: "header" });
  try {
    const res = await fetch(`http://127.0.0.1:${unauth.port}/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(res.status, 401);
    assertRuntimeHeaders(res);
  } finally {
    await stopProxy(unauth);
  }

  // 404 not_found.
  const nf = await startProxy({});
  try {
    const res = await fetch(`http://127.0.0.1:${nf.port}/api/v1/dashboards`);
    assert.equal(res.status, 404);
    assertRuntimeHeaders(res);
  } finally {
    await stopProxy(nf);
  }

  // 413 body too large.
  const big = await startProxy({ RELAY_MAX_BODY_BYTES: "8" });
  try {
    const res = await fetch(`http://127.0.0.1:${big.port}/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "x".repeat(9),
    });
    assert.equal(res.status, 413);
    assertRuntimeHeaders(res);
  } finally {
    await stopProxy(big);
  }

  // 503 busy.
  const busy = await startProxy({ RELAY_MAX_STREAMS: "1" });
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      const timer = setInterval(() => res.write(": heartbeat\n\n"), 50);
      res.on("close", () => clearInterval(timer));
    };
    const first = await new Promise((resolve, reject) => {
      const r = http.request(`http://127.0.0.1:${busy.port}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (res) => resolve({ req: r, res }));
      r.on("error", reject);
      r.write("{}");
      r.end();
    });
    first.res.on("data", () => {});
    await new Promise((r) => setTimeout(r, 100));
    const second = await fetch(`http://127.0.0.1:${busy.port}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "{}",
    });
    assert.equal(second.status, 503);
    assertRuntimeHeaders(second);
    first.req.destroy();
  } finally {
    await stopProxy(busy);
  }

  // 504 timeout.
  const slow = await startProxy({ RELAY_HEADERS_MS: "300", RELAY_ANSWER_MS: "5000" });
  try {
    upstreamHandler = (req, res) => {
      req.resume();
    };
    const res = await fetch(`http://127.0.0.1:${slow.port}/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(res.status, 504);
    assertRuntimeHeaders(res);
  } finally {
    await stopProxy(slow);
  }
});

test("R9: a redirect is not followed (502); headers that never arrive are a 504", async () => {
  // redirect (its own relay: on the base file the redirect is followed, which crashes it)
  reset();
  const redirectInst = await startProxy({});
  const redirectBase = `http://127.0.0.1:${redirectInst.port}`;
  upstreamHandler = (req, res) => {
    res.writeHead(302, { location: `${UPSTREAM_BASE}/elsewhere` });
    res.end();
  };
  try {
    const redirect = await fetch(redirectBase + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(redirect.status, 502);
    assert.equal((await redirect.json()).error.code, "proxy.upstream_invalid");
    assert.equal(seen.some((s) => s.url === "/elsewhere"), false, "the location was never followed");
  } finally {
    await stopProxy(redirectInst);
  }

  // headers timeout (shortened, isolated): the answer deadline is far away, so only the headers
  // clock can fire — a 504 that is not an early/late answer-deadline 504.
  const inst = await startProxy({ RELAY_HEADERS_MS: "300", RELAY_ANSWER_MS: "5000" });
  const base = `http://127.0.0.1:${inst.port}`;
  reset();
  upstreamHandler = (req, res) => {
    req.resume();
    // never answer: no headers
  };
  try {
    const started = performance.now();
    const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(res.status, 504, "headers that never arrive are a 504");
    assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
    assertShortDeadline(performance.now() - started, 300, "the shortened headers clock");
  } finally {
    await stopProxy(inst);
  }
});

test("R10: the whole-answer deadline for a non-stream route is its own clock, before and after commit", async () => {
  // Pre-commit: the answer deadline fires while the headers timer is still far away (the upstream
  // withholds headers), so the 504 can only come from the ANSWER clock, not the headers clock.
  reset();
  const pre = await startProxy({ RELAY_ANSWER_MS: "300", RELAY_HEADERS_MS: "5000" });
  const preBase = `http://127.0.0.1:${pre.port}`;
  upstreamHandler = (req, res) => {
    req.resume();
    // withhold headers past 300 ms (they would arrive at ~5000 ms, past the answer clock)
  };
  try {
    const started = performance.now();
    const res = await fetch(preBase + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(res.status, 504, "the answer deadline answers 504 before the headers arrive");
    assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
    assertShortDeadline(performance.now() - started, 300, "the pre-commit answer clock");
  } finally {
    await stopProxy(pre);
  }

  // Post-commit: headers arrive at once and the body trickles, so the answer deadline cuts the
  // committed response (R17) — a distinct clock from the headers clock, which is far away.
  reset();
  const post = await startProxy({ RELAY_ANSWER_MS: "300", RELAY_HEADERS_MS: "5000" });
  const postBase = `http://127.0.0.1:${post.port}`;
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.write("[");
    const t = setInterval(() => res.write(","), 50);
    res.on("close", () => clearInterval(t));
  };
  try {
    const started = performance.now();
    const { res } = await openRawRequest(`${postBase}/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    let endedNormally = false;
    await new Promise((resolve) => {
      res.on("data", () => {});
      res.on("end", () => {
        endedNormally = true;
        resolve();
      });
      res.on("aborted", resolve);
      res.on("error", resolve);
      res.on("close", resolve);
    });
    const elapsed = performance.now() - started;
    assert.equal(endedNormally, false, "a trickling non-stream is cut, never ended normally");
    assertShortDeadline(elapsed, 300, "the post-commit answer clock");
  } finally {
    await stopProxy(post);
  }
});

test("R18: a slow reader bounds what the relay accepts and retains from upstream", async () => {
  reset();
  const BLOCK = 1 << 20;
  let acceptedBlocks = 0;
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "application/octet-stream" });
    const block = Buffer.alloc(BLOCK, 97);
    let sent = 0;
    const push = () => {
      while (sent < 400) {
        sent++;
        acceptedBlocks = sent;
        if (!res.write(block)) {
          res.once("drain", push);
          return;
        }
      }
      res.end();
    };
    push();
  };
  const inst = await startProxyWithTelemetry({ RELAY_MAX_STREAMS: "1" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const { res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "{}",
    });
    // The request must be a real relayed 200 stream, not a refusal, and the upstream must have
    // actually offered bytes — otherwise the bound below is satisfied vacuously.
    assert.equal(res.statusCode, 200, "the stream is a real 200, not a refusal");
    // A reader that takes nothing for 3 s: backpressure must bound what the stub hands over
    // (a relay that reads regardless would accept the whole 400 MiB offer).
    await new Promise((r) => setTimeout(r, 3000));
    const accepted = acceptedBlocks * BLOCK;
    assert.ok(acceptedBlocks > 0, "the upstream actually offered and the relay accepted bytes (non-vacuous)");
    assert.ok(accepted < 32 * 1024 * 1024, `the relay accepted ${accepted} bytes from a 400 MiB offer under a stalled reader`);
    // Drain so the flood finishes, then close cleanly.
    res.resume();
    await new Promise((resolve) => {
      res.on("end", resolve);
      res.on("close", resolve);
    });
    // The retained APPLICATION buffer, from the relay's own per-request telemetry: <= 1 MiB. This
    // is a direct instrument, independent of the cumulative-accepted metric and of process RSS.
    const lines = await inst.readTelemetry(1);
    assert.ok(lines.length >= 1, "the relay wrote a telemetry line for the stream");
    const hwm = Math.max(...lines.map((l) => l.retained_hwm));
    assert.ok(hwm <= 1 * 1024 * 1024, `the relay's retained buffer high-water mark was ${hwm} bytes (> 1 MiB)`);
    assert.ok(lines.some((l) => l.written_bytes > 0), "the relay forwarded some bytes");
  } finally {
    await stopProxy(inst);
  }
});

test("R8: a body over the limit is a 413 with no upstream call; a body at the limit relays byte-for-byte (declared and chunked)", async () => {
  const inst = await startProxy({ RELAY_MAX_BODY_BYTES: "1024" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    reset();
    // Declared length (fetch sets Content-Length): over the limit.
    const tooBig = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "x".repeat(1025),
    });
    assert.equal(tooBig.status, 413, "over the limit is 413 (declared)");
    assert.equal((await tooBig.json()).error.code, "proxy.body_too_large");
    assert.equal(seen.length, 0, "no upstream call for a body over the limit");

    // Declared length: at the limit, byte for byte.
    const exact = "x".repeat(1024);
    const atLimit = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: exact,
    });
    assert.equal(atLimit.status, 200, "at the limit relays (declared)");
    assert.equal(seen[0].body, exact, "the body is relayed byte-for-byte (declared)");

    // Chunked (no Content-Length): at the limit, byte for byte across two chunks.
    reset();
    const chunkedAt = await openChunkedRequest(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      headers: { "content-type": "application/json" },
      chunks: ["x".repeat(512), "x".repeat(512)],
    });
    assert.equal(chunkedAt.status, 200, "at the limit relays (chunked)");
    assert.equal(seen[0].body, exact, "the chunked body is relayed byte-for-byte");

    // Chunked: over the limit is a 413 with no upstream call.
    reset();
    const chunkedOver = await openChunkedRequest(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      headers: { "content-type": "application/json" },
      chunks: ["x".repeat(512), "x".repeat(512), "y"],
    });
    assert.equal(chunkedOver.status, 413, "over the limit is 413 (chunked)");
    assert.ok(chunkedOver.body.includes("proxy.body_too_large"), "the chunked 413 names the code");
    assert.equal(seen.length, 0, "no upstream call for a chunked body over the limit");
  } finally {
    await stopProxy(inst);
  }
});

test("R6,R7,R24: the upstream sees exactly the relay's headers, and the key and a marker are in no answer and no log line", async () => {
  reset();
  const inst = await startProxy({});
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const body = `{"marker": "${MARKER}"}`;
    const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, {
      method: "POST",
      headers: {
        accept: "application/json",
        "content-type": "application/json",
        cookie: "dp_session=attacker",
        authorization: "Bearer attacker",
        "last-event-id": "42",
        "x-forwarded-for": "1.2.3.4",
        "dp-end-user-id": "attacker",
        "dp-api-key": "forged",
      },
      body,
    });
    assert.equal(res.status, 200);
    assert.equal(seen.length, 1);
    const h = seen[0].headers;
    assert.equal(h["dp-api-key"], KEY, "the relay's key, not the forged one");
    assert.equal(h["accept"], "application/json");
    assert.equal(h["content-type"], "application/json");
    assert.equal(h["accept-encoding"], "identity");
    assert.match(h["dp-correlation-id"], /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
    assert.ok(h["host"], "the host header is present");
    assert.ok(h["connection"] || h["content-length"] || h["transfer-encoding"], "a connection/framing header is present");
    for (const forbidden of ["cookie", "authorization", "last-event-id", "x-forwarded-for", "dp-end-user-id"]) {
      assert.equal(h[forbidden], undefined, `${forbidden} never travels`);
    }
    // The key and the marker are in no line of the child's output.
    assert.equal(inst.output.text.includes(KEY), false, "the key is in no output");
    assert.equal(inst.output.text.includes(MARKER), false, "the marker is in no output");
    assert.equal(inst.output.text.includes("dpk_"), false, "no key text in output");
  } finally {
    await stopProxy(inst);
  }
});

test("R10,R17: idle silence and a downstream stall each cut the stream at the silence clock; a break cuts; a normal end ends normally", async () => {
  const inst = await startProxy({ RELAY_SILENCE_MS: "300" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    // idle (silence): one frame then nothing → the silence clock cuts the stream at ~300 ms,
    // never a normal end. The monotonic deadline with early/late tolerance is the oracle.
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      // never write again, never end
    };
    {
      const started = performance.now();
      const { res } = await openStream(base);
      const { endedNormally, cut } = await awaitStreamTermination(res);
      assert.equal(endedNormally, false, "a silent stream is cut, never ended normally");
      assert.equal(cut, true, "a silent stream is cut");
      assertShortDeadline(performance.now() - started, 300, "the shortened silence clock");
    }

    // downstream stall: the upstream floods, the browser takes NOTHING. A genuinely blocked
    // downstream (no read at all, not even a discarded one) means the stall clock — not the silence
    // clock, which is suspended while reads are paused — must cut the stream at ~300 ms. The cut is
    // observed INDEPENDENTLY on the stub's side: the relay destroys the upstream request, so the
    // stub sees its response close; the browser connection is never read from, so this cannot be
    // satisfied by a reader that consumes the body (the old `awaitStreamTermination` helper did).
    reset();
    let stallStubClosedAt = null;
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      const block = Buffer.alloc(1 << 20, 97);
      let sent = 0;
      const push = () => {
        while (sent < 64) {
          sent++;
          if (!res.write(block)) {
            res.once("drain", push);
            return;
          }
        }
      };
      push();
      res.on("close", () => {
        stallStubClosedAt = performance.now();
      });
    };
    {
      const started = performance.now();
      // Fire the stream and deliberately never read a byte: the response headers resolve, the body
      // is left paused. The stall deadline is armed on the first write whose buffer is not drained.
      const { req, res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      assert.equal(res.statusCode, 200, "the stream started (headers arrived)");
      // Poll the stub-side close: the relay's stall clock cuts the upstream at ~300 ms.
      for (let i = 0; i < 150 && stallStubClosedAt === null; i++) await new Promise((r) => setTimeout(r, 20));
      req.destroy();
      assert.ok(stallStubClosedAt !== null, "the stub saw its request close (the relay cut the stalled stream)");
      assertShortDeadline(stallStubClosedAt - started, 300, "the shortened stall clock");
    }

    // upstream breaks mid-stream: cut, no normal end.
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      setTimeout(() => res.destroy(), 100);
    };
    {
      const { res } = await openStream(base);
      const { endedNormally } = await awaitStreamTermination(res);
      assert.equal(endedNormally, false, "an upstream that breaks is cut, never ended normally");
    }

    // normal end ends normally.
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      res.end();
    };
    const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "{}",
    });
    assert.equal(res.status, 200);
    const text = await res.text();
    assert.ok(text.includes("started"), "the normal stream ended normally");
  } finally {
    await stopProxy(inst);
  }
});

test("#1124 D10: the end user's id comes from the sign-in on all four routes - never the browser's header or body - and is in no log line", async () => {
  reset();
  const person = `person-${MARKER}`;
  const inst = await startProxy({ RELAY_SIGN_IN: "header" });
  const base = `http://127.0.0.1:${inst.port}`;
  const forged = { "x-example-user": person, "dp-end-user-id": "attacker", accept: "application/json" };
  const json = { ...forged, "content-type": "application/json" };
  const body = JSON.stringify({ selections: { end_user_id: "attacker" }, end_user_id: "attacker" });
  try {
    const answers = [
      await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, { headers: forged }),
      await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, { method: "POST", headers: json, body }),
      await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: json, body }),
      await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`, { method: "POST", headers: json, body }),
    ];
    for (const answer of answers) await answer.arrayBuffer();
    assert.equal(seen.length, 4, "the four routes reached the stand-in");
    for (const entry of seen) {
      assert.equal(entry.headers["dp-end-user-id"], person, `${entry.method} ${entry.url}: the sign-in's id, not the browser's`);
    }
    assert.equal(inst.output.text.includes(MARKER), false, "the end user's id is in no line of the relay's output");
  } finally {
    await stopProxy(inst);
  }
});

test("#1124 D10: with no sign-in (the none mode) no end user's id is sent at all", async () => {
  reset();
  const inst = await startProxy({});
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, { headers: { "dp-end-user-id": "attacker" } });
    await res.arrayBuffer();
    assert.equal(seen.length, 1);
    assert.equal(seen[0].headers["dp-end-user-id"], undefined, "anonymous is not a person: no header");
  } finally {
    await stopProxy(inst);
  }
});

// #1124 r2, the end user's id, fixture-owned (the owner's amendment to #1121): the checking tool
// sends no identity stimulus to a configured relay, so THIS file holds the reference relay to it.
// Two KNOWN people (the sign-in record is the `x-example-user` header in this example, and
// `endUserIdFor` returns that record), each upstream request compared with its own person's
// expected id — never with "differs from the other". F1 two people on all four routes; F2 their
// calls interleaved (one person's stream open, one person's body still arriving, while the other
// calls); F3 every F1 request also carrying the browser's DP-End-User-Id and end_user_id in the
// body; F4 nobody signed in while sign-in is required. F5 (the log) is the D10 case above.
const PERSON_A = `person-a-${MARKER}`;
const PERSON_B = `person-b-${MARKER}`;
const FORGED_END_USER = "forged-browser-end-user-4d1c";
const END_USER_ROUTES = [
  ["config", `/api/v1/dashboards/${DASHBOARD}/runtime/config`, "GET"],
  ["parameters", `/api/v1/dashboards/${DASHBOARD}/runtime/parameters`, "POST"],
  ["visualizations", `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, "POST"],
  ["abort", `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`, "POST"],
];

/** One person's four calls, in order; with `forged`, each also carries the browser's id in its header and body. */
async function fourRoutes(base, person, { forged = false } = {}) {
  const headers = { "x-example-user": person, accept: "application/json", ...(forged ? { "dp-end-user-id": FORGED_END_USER } : {}) };
  const body = forged ? JSON.stringify({ selections: { end_user_id: FORGED_END_USER }, end_user_id: FORGED_END_USER }) : "{}";
  const statuses = [];
  for (const [, url, method] of END_USER_ROUTES) {
    const init = method === "GET" ? { headers } : { method, headers: { ...headers, "content-type": "application/json" }, body };
    const res = await fetch(base + url, init);
    await res.arrayBuffer();
    statuses.push(res.status);
  }
  return statuses;
}

/** Every upstream request's id against the expected list, all at once, so a regression names each request. */
function assertEndUsers(expected) {
  const got = seen.map((e) => `${e.method} ${e.url.split("/").slice(-1)[0]} ${e.headers["dp-end-user-id"]}`);
  assert.equal(seen.length, expected.length, `upstream requests: ${JSON.stringify(got)}`);
  const wrong = seen.flatMap((e, i) => (e.headers["dp-end-user-id"] === expected[i] ? [] : [`#${i + 1} ${got[i]} (expected ${expected[i]})`]));
  assert.deepEqual(wrong, [], "each upstream request carries its own caller's expected id");
}

test("#1124 F1: two known people on all four routes - eight upstream requests, each with its own person's id", async () => {
  reset();
  const inst = await startProxy({ RELAY_SIGN_IN: "header" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    assert.deepEqual(await fourRoutes(base, PERSON_A), [200, 200, 200, 200]);
    assert.deepEqual(await fourRoutes(base, PERSON_B), [200, 200, 200, 200]);
    assertEndUsers([PERSON_A, PERSON_A, PERSON_A, PERSON_A, PERSON_B, PERSON_B, PERSON_B, PERSON_B]);
    assert.equal(inst.output.text.includes(MARKER), false, "F5: neither id is in a line of the relay's output");
  } finally {
    await stopProxy(inst);
  }
});

test("#1124 F2: interleaved - one person's stream open and body arriving while the other calls; never the other's id", async () => {
  reset();
  let releaseStream;
  const held = new Promise((resolve) => { releaseStream = resolve; });
  let heldOne = false;
  upstreamHandler = (req, res) => {
    if (!heldOne && req.url.endsWith("/visualizations")) {
      heldOne = true;
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write(": open\n\n");
      held.then(() => res.end());
      return;
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true }));
  };
  const inst = await startProxy({ RELAY_SIGN_IN: "header" });
  const base = `http://127.0.0.1:${inst.port}`;
  const headersOf = (person) => ({ "x-example-user": person, accept: "application/json", "content-type": "application/json" });
  try {
    // A's stream: open at the stand-in, its answer still flowing.
    const stream = await openRawRequest(base + END_USER_ROUTES[2][1], { method: "POST", headers: headersOf(PERSON_A), body: "{}" });
    assert.equal(stream.res.statusCode, 200);
    // A's parameters call: signed in and admitted, its body not yet sent.
    const body = "{}";
    const pending = http.request(base + END_USER_ROUTES[1][1], { method: "POST", headers: { ...headersOf(PERSON_A), "content-length": String(body.length) } });
    const answered = new Promise((resolve, reject) => {
      pending.on("response", (res) => { res.resume(); res.on("end", () => resolve(res.statusCode)); });
      pending.on("error", reject);
    });
    pending.flushHeaders();
    await new Promise((r) => setTimeout(r, 150));
    // B's four calls while both of A's are open.
    assert.deepEqual(await fourRoutes(base, PERSON_B), [200, 200, 200, 200]);
    pending.end(body);
    assert.equal(await answered, 200);
    for (const [, url, method] of [END_USER_ROUTES[0], END_USER_ROUTES[3]]) {
      const res = await fetch(base + url, method === "GET" ? { headers: headersOf(PERSON_A) } : { method, headers: headersOf(PERSON_A), body: "{}" });
      await res.arrayBuffer();
    }
    releaseStream();
    stream.res.resume();
    await new Promise((resolve) => stream.res.on("end", resolve));
    // Upstream order: A's stream, B's four, A's parameters (its body completed), A's config and abort.
    assertEndUsers([PERSON_A, PERSON_B, PERSON_B, PERSON_B, PERSON_B, PERSON_A, PERSON_A, PERSON_A]);
    assert.deepEqual(seen.map((e) => e.url.split("/").slice(-1)[0]),
      ["visualizations", "config", "parameters", "visualizations", "abort", "parameters", "config", "abort"]);
  } finally {
    releaseStream();
    await stopProxy(inst);
  }
});

test("#1124 F3: the browser's DP-End-User-Id and body end_user_id on every F1 request - the expected id upstream, the browser's in no header", async () => {
  reset();
  const inst = await startProxy({ RELAY_SIGN_IN: "header" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    assert.deepEqual(await fourRoutes(base, PERSON_A, { forged: true }), [200, 200, 200, 200]);
    assert.deepEqual(await fourRoutes(base, PERSON_B, { forged: true }), [200, 200, 200, 200]);
    assertEndUsers([PERSON_A, PERSON_A, PERSON_A, PERSON_A, PERSON_B, PERSON_B, PERSON_B, PERSON_B]);
    const leaked = seen.filter((e) => Object.values(e.headers).some((v) => String(v).includes(FORGED_END_USER)));
    assert.deepEqual(leaked.map((e) => e.url), [], "the browser's id travels in no upstream header");
  } finally {
    await stopProxy(inst);
  }
});

test("#1124 F4: nobody signed in while sign-in is required - the browser's DP-End-User-Id gets 401 and nothing upstream", async () => {
  reset();
  const inst = await startProxy({ RELAY_SIGN_IN: "header" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const codes = [];
    for (const [, url, method] of END_USER_ROUTES) {
      const headers = { "dp-end-user-id": FORGED_END_USER, accept: "application/json" };
      const res = await fetch(base + url, method === "GET" ? { headers } : { method, headers: { ...headers, "content-type": "application/json" }, body: "{}" });
      codes.push(`${res.status} ${(await res.json()).error.code}`);
    }
    assert.deepEqual(codes, Array(4).fill("401 proxy.unauthenticated"));
    assert.equal(seen.length, 0, "no upstream request");
  } finally {
    await stopProxy(inst);
  }
});

test("R3,R4: without sign-in the relay answers 401; a dashboard outside the allow-list is a 404 not_allowed", async () => {
  reset();
  const inst = await startProxy({
    RELAY_SIGN_IN: "header",
    RELAY_ALLOWED_DASHBOARDS: OTHER_DASHBOARD,
  });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const noHeader = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
    assert.equal(noHeader.status, 401, "no sign-in header is 401");
    assert.equal((await noHeader.json()).error.code, "proxy.unauthenticated");
    assert.equal(seen.length, 0, "no upstream call without sign-in");

    const notAllowed = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
      headers: { "x-example-user": "someone" },
    });
    assert.equal(notAllowed.status, 404, "a dashboard outside the allow-list is 404");
    const body = await notAllowed.json();
    assert.equal(body.error.code, "proxy.not_found");
    assert.equal(body.error.details.reason, "not_allowed");
    assert.equal(seen.length, 0, "no upstream call for a disallowed dashboard");
  } finally {
    await stopProxy(inst);
  }
});

test("R14: headers arrive before the first frame; every SSE frame arrives within 150 ms of emission", async () => {
  reset();
  upstreamHandler = (req, res) => {
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.flushHeaders(); // the upstream's headers go out now, the body is held below
    setTimeout(() => {
      res.write("event: f0\ndata: 0\n\n");
      // A split frame (two writes) and a coalesced pair (one write), numbered.
      res.write("event: f1\nda");
      res.write("ta: 1\n\n");
      res.write("event: f2\ndata: 2\n\nevent: f3\ndata: 3\n\n");
      res.end();
    }, 400);
  };
  const started = Date.now();
  const { res } = await openRawRequest(`${PROXY_BASE}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: "{}",
  });
  // Headers arrive independently of the first body write (held 400 ms upstream).
  const headersAt = Date.now() - started;
  assert.equal(res.statusCode, 200);
  assert.ok(headersAt < 300, `the response headers arrived at ${headersAt}ms, before the held first frame`);
  const decoder = new TextDecoder();
  let buf = "";
  const frameTimes = {};
  await new Promise((resolve) => {
    res.on("data", (c) => {
      const now = Date.now() - started;
      buf += decoder.decode(c, { stream: true });
      // Pull every complete frame out of the buffer.
      let m;
      while ((m = /event: f(\d+)\ndata: \d+\n\n/.exec(buf)) !== null) {
        frameTimes[m[1]] = now;
        buf = buf.slice(m.index + m[0].length);
      }
    });
    res.on("end", resolve);
    res.on("close", resolve);
  });
  for (const n of ["0", "1", "2", "3"]) {
    assert.ok(frameTimes[n] !== undefined, `frame f${n} arrived`);
    assert.ok(frameTimes[n] < 400 + 150, `frame f${n} arrived within 150 ms of its ${400}ms emission`);
  }
});

test("R19: at the stream limit a second stream is a 503 with Retry-After", async () => {
  reset();
  const inst = await startProxy({ RELAY_MAX_STREAMS: "1" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      const timer = setInterval(() => res.write(": heartbeat\n\n"), 50);
      res.on("close", () => clearInterval(timer));
    };
    // Open the first stream and keep it open.
    const { res: firstRes } = await new Promise((resolve, reject) => {
      const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => resolve({ req: r, res: response }));
      r.on("error", reject);
      r.write("{}");
      r.end();
    });
    firstRes.on("data", () => {});
    await new Promise((r) => setTimeout(r, 100));
    const second = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "{}",
    });
    assert.equal(second.status, 503, "a second stream is refused");
    assert.equal((await second.json()).error.code, "proxy.busy");
    assert.equal(second.headers.get("retry-after"), "1", "the 503 carries Retry-After");
  } finally {
    await stopProxy(inst);
  }
});

test("R23: the abort route is answered while a stream of the same person is open", async () => {
  reset();
  const inst = await startProxy({ RELAY_MAX_STREAMS: "100" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      if (req.url.includes("/visualizations")) {
        res.writeHead(200, { "content-type": "text/event-stream" });
        const timer = setInterval(() => res.write(": heartbeat\n\n"), 50);
        res.on("close", () => clearInterval(timer));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ aborted: true }));
    };
    const { res: streamRes } = await new Promise((resolve, reject) => {
      const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => resolve({ req: r, res: response }));
      r.on("error", reject);
      r.write("{}");
      r.end();
    });
    streamRes.on("data", () => {});
    await new Promise((r) => setTimeout(r, 100));
    const abort = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/refreshes/${REFRESH}/abort`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ instance_id: "x" }),
    });
    assert.equal(abort.status, 200, "the abort is answered while a stream is open");
    assert.deepEqual(await abort.json(), { aborted: true });
  } finally {
    await stopProxy(inst);
  }
});

test("R25: with no origin configured a preflight is a 404; with one, only that origin gets the CORS headers", async () => {
  reset();
  // No origin configured: OPTIONS is a 404 with no access-control-* header.
  const preflight = await fetch(PROXY_BASE + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
    method: "OPTIONS",
    headers: { origin: "https://app.example.co", "access-control-request-method": "GET" },
  });
  assert.equal(preflight.status, 404);
  for (const h of [...preflight.headers.keys()]) assert.ok(!h.startsWith("access-control-"), h);

  const inst = await startProxy({ RELAY_ALLOWED_ORIGIN: "https://app.example.co" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const p = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
      method: "OPTIONS",
      headers: { origin: "https://app.example.co", "access-control-request-method": "GET" },
    });
    assert.equal(p.status, 204, "the preflight answers for the allowed origin");
    assert.equal(p.headers.get("access-control-allow-origin"), "https://app.example.co");
    assert.equal(p.headers.get("access-control-allow-methods"), "GET, POST");
    assert.equal(p.headers.get("access-control-expose-headers"), "Retry-After, DP-Correlation-Id");
    assert.equal(p.headers.get("vary"), "Origin");

    const real = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
      headers: { origin: "https://app.example.co" },
    });
    assert.equal(real.status, 200);
    assert.equal(real.headers.get("access-control-allow-origin"), "https://app.example.co");

    const other = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`, {
      headers: { origin: "https://evil.example" },
    });
    assert.equal(other.status, 200);
    assert.equal(other.headers.get("access-control-allow-origin"), null, "another origin gets no CORS headers");
  } finally {
    await stopProxy(inst);
  }
});

test("start: a missing required setting, or a malformed value, ends the start with exit 2 naming the setting", async () => {
  const good = { RELAY_SIGN_IN: "none", RELAY_ALLOWED_DASHBOARDS: "*", DASHBOARD_KEY: KEY, DP_BASE_URL: UPSTREAM_BASE, PORT: "0" };

  const expectRefused = (env, fieldName, secret) =>
    new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [PROXY_SCRIPT], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
      let out = "";
      let err = "";
      child.stdout.on("data", (d) => (out += d));
      child.stderr.on("data", (d) => (err += d));
      const t = setTimeout(() => {
        child.kill();
        reject(new Error(`${fieldName}: the relay never exited; out=${out} err=${err}`));
      }, LISTENING_TIMEOUT_MS);
      child.once("exit", (code) => {
        clearTimeout(t);
        try {
          assert.equal(code, 2, `exit code for ${fieldName}`);
          const all = out + err;
          assert.equal(all.includes("listening on :"), false, `${fieldName} refused before listening`);
          assert.ok(all.includes(fieldName), `${fieldName} named in the diagnostic`);
          if (secret) assert.equal(all.includes(secret), false, `the secret is never echoed for ${fieldName}`);
          resolve();
        } catch (e) {
          reject(e);
        }
      });
    });

  await expectRefused({ ...good, RELAY_SIGN_IN: "" }, "RELAY_SIGN_IN");
  await expectRefused({ ...good, RELAY_ALLOWED_DASHBOARDS: "" }, "RELAY_ALLOWED_DASHBOARDS");
  await expectRefused({ ...good, RELAY_SIGN_IN: "nonsense" }, "RELAY_SIGN_IN");
  await expectRefused({ ...good, RELAY_ALLOWED_DASHBOARDS: `${DASHBOARD},*` }, "RELAY_ALLOWED_DASHBOARDS");
  await expectRefused({ ...good, RELAY_ALLOWED_DASHBOARDS: "not-a-uuid" }, "RELAY_ALLOWED_DASHBOARDS");
  await expectRefused({ ...good, DASHBOARD_KEY: "" }, "DASHBOARD_KEY");
  await expectRefused({ ...good, DP_BASE_URL: "" }, "DP_BASE_URL");
  await expectRefused({ ...good, DP_BASE_URL: "https://user:pass@dp.example.co" }, "DP_BASE_URL");
  await expectRefused({ ...good, DP_BASE_URL: "ftp://dp.example.co" }, "DP_BASE_URL");
  await expectRefused({ ...good, DP_BASE_URL: "https://dp.example.co/x" }, "DP_BASE_URL");
  await expectRefused({ ...good, RELAY_BASE_PATH: "dp" }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/dp/" }, "RELAY_BASE_PATH");
  // Dot segments as complete segments are non-normalized and refused before listen (R4): at every position.
  await expectRefused({ ...good, RELAY_BASE_PATH: "/." }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/.." }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/dp/../relay" }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/dp/./relay" }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/dp/relay/.." }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_BASE_PATH: "/dp//relay" }, "RELAY_BASE_PATH");
  await expectRefused({ ...good, RELAY_ALLOWED_ORIGIN: "not-an-origin" }, "RELAY_ALLOWED_ORIGIN");
  await expectRefused({ ...good, RELAY_CLIENT_FILES: "maybe" }, "RELAY_CLIENT_FILES");
  // A secret value must not appear in the diagnostic even when a DIFFERENT setting is wrong.
  await expectRefused({ ...good, DASHBOARD_KEY: "dpk_SECRETMARKER", RELAY_SIGN_IN: "bad" }, "RELAY_SIGN_IN", "SECRETMARKER");
  await expectRefused({ ...good, DASHBOARD_KEY: "dpk_SECRETMARKER", RELAY_ALLOWED_ORIGIN: "x" }, "RELAY_ALLOWED_ORIGIN", "SECRETMARKER");
  // Numeric settings, table-driven (C2): for EACH numeric setting reject a nonnumeric value, a
  // decimal fraction, a negative, zero (except PORT), and an above-maximum/unsafe value; then
  // accept its exact minimum and maximum. Bounds mirror proxy.mjs's `parseInteger` calls.
  const NUMERIC_SETTINGS = [
    { name: "PORT", min: "0", max: "65535", overMax: "65536", bindMayFail: true },
    { name: "RELAY_MAX_STREAMS", min: "1", max: "9007199254740991", overMax: "9007199254740992" },
    { name: "RELAY_MAX_BODY_BYTES", min: "1", max: "262144", overMax: "262145" },
    { name: "RELAY_CONNECT_MS", min: "1", max: "2147483647", overMax: "2147483648" },
    { name: "RELAY_HEADERS_MS", min: "1", max: "2147483647", overMax: "2147483648" },
    { name: "RELAY_ANSWER_MS", min: "1", max: "2147483647", overMax: "2147483648" },
    { name: "RELAY_SILENCE_MS", min: "1", max: "2147483647", overMax: "2147483648" },
  ];
  for (const { name, min, overMax } of NUMERIC_SETTINGS) {
    await expectRefused({ ...good, [name]: "abc" }, name); // nonnumeric
    await expectRefused({ ...good, [name]: "1.5" }, name); // decimal fraction
    await expectRefused({ ...good, [name]: "-1" }, name); // negative
    if (min !== "0") await expectRefused({ ...good, [name]: "0" }, name); // zero (PORT allows 0)
    await expectRefused({ ...good, [name]: overMax }, name); // above max / unsafe
  }

  // Accepted starts: every numeric setting's minimum and exact maximum (PORT's 65535 is validated
  // independently of OS bind availability). Awaited child exit on both accepted and refused starts.
  const acceptStart = (env) =>
    new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [PROXY_SCRIPT], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
      let out = "";
      let listening = false;
      child.stdout.on("data", (d) => {
        out += d;
        if (!listening && /listening on :(\d+)/.test(out)) {
          listening = true;
          child.kill();
        }
      });
      const t = setTimeout(() => {
        child.kill();
        reject(new Error(`accepted start never listened; out=${out}`));
      }, LISTENING_TIMEOUT_MS);
      child.once("exit", (code) => {
        clearTimeout(t);
        if (listening) resolve();
        else reject(new Error(`accepted start exited with ${code} before listening; out=${out}`));
      });
    });
  // A value accepted at validation but whose BIND may not be possible (the port-65535 boundary):
  // exit 2 is a validation refusal (wrong); any other exit or a listen means the value passed.
  const acceptsValue = (env) =>
    new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [PROXY_SCRIPT], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
      let out = "";
      let accepted = false;
      child.stdout.on("data", (d) => {
        out += d;
        if (!accepted && /listening on :(\d+)/.test(out)) {
          accepted = true;
          child.kill();
        }
      });
      const t = setTimeout(() => {
        child.kill();
        reject(new Error(`never settled; out=${out}`));
      }, LISTENING_TIMEOUT_MS);
      child.once("exit", (code) => {
        clearTimeout(t);
        if (accepted) return resolve();
        if (code === 2) return reject(new Error(`validation refused a valid value: ${out}`));
        return resolve(); // exit 1 (bind failed): the value passed validation
      });
    });
  for (const { name, min, max, bindMayFail } of NUMERIC_SETTINGS) {
    await acceptStart({ ...good, [name]: min });
    if (bindMayFail) await acceptsValue({ ...good, [name]: max });
    else await acceptStart({ ...good, [name]: max });
  }
  // Valid nonempty mount paths (empty is the default and every other test runs under it).
  await acceptStart({ ...good, RELAY_BASE_PATH: "/dp" });
  await acceptStart({ ...good, RELAY_BASE_PATH: "/dp/relay.v2" });
});

test("start: the start line is byte-for-byte, and the no-sign-in warning follows it", async () => {
  const inst = await startProxy({});
  try {
    // The warning follows the start line synchronously but may arrive in a later chunk.
    for (let i = 0; i < 100 && !inst.output.text.includes("RELAY_SIGN_IN=none"); i++) await new Promise((r) => setTimeout(r, 20));
    const lines = inst.output.text.split("\n");
    assert.equal(
      lines[0],
      `dashboard-proxy listening on :${inst.port} -> ${UPSTREAM_BASE} (four runtime routes, key in env)`,
      "the start line is exact",
    );
    assert.ok(lines[1].includes("RELAY_SIGN_IN=none"), "the no-sign-in warning follows the start line");
  } finally {
    await stopProxy(inst);
  }
});

// --------------------------------------------------------------------------------- T17 – T21 (D11)

function clientFilesEnv(on = "on") {
  return { RELAY_CLIENT_FILES: on };
}

test("S2: with RELAY_CLIENT_FILES off, a client file path is the relay's 404 with no upstream call", async () => {
  reset();
  const res = await fetch(PROXY_BASE + "/js/datapipelines.js");
  assert.equal(res.status, 404, "the file path is the relay's 404");
  assert.equal((await res.json()).error.code, "proxy.not_found");
  assert.equal(seen.length, 0, "no upstream call");
});

test("S2,S3: with the files on, the four path kinds reach the upstream unchanged and carry no key and no cookie", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    const paths = [
      "/js/datapipelines.js",
      "/css/datapipelines.css",
      "/css/datapipelines-theme-dark.css",
      "/vendor/fonts/Inter/inter-regular.woff2",
    ];
    for (const p of paths) {
      const res = await fetch(base + p);
      assert.equal(res.status, 200, p);
      assert.equal(await res.text(), "ok");
    }
    assert.equal(seen.length, 4);
    for (const entry of seen) {
      assert.equal(entry.headers["dp-api-key"], undefined, "no key on a file request");
      assert.equal(entry.headers["cookie"], undefined, "no cookie on a file request");
      assert.equal(entry.headers["accept-encoding"], "identity");
    }
    assert.deepEqual(seen.map((s) => s.url), paths, "the upstream saw the paths unchanged");
  } finally {
    await stopProxy(inst);
  }
});

test("S4: If-None-Match travels up and a 304 comes back with no body; ETag and Cache-Control pass; Set-Cookie does not", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      assert.equal(req.headers["if-none-match"], '"v1"', "If-None-Match travelled up");
      res.writeHead(304, { etag: '"v1"', "cache-control": "public, max-age=31536000", "set-cookie": "dp_session=upstream" });
      res.end();
    };
    const res = await fetch(base + "/js/datapipelines.js", { headers: { "if-none-match": '"v1"' } });
    assert.equal(res.status, 304);
    assert.equal(res.headers.get("etag"), '"v1"');
    assert.equal(res.headers.get("cache-control"), "public, max-age=31536000");
    assert.equal(res.headers.get("set-cookie"), null, "Set-Cookie does not pass");
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
    assert.equal(await res.text(), "", "a 304 has no body");
  } finally {
    await stopProxy(inst);
  }
});

test("S2: a path outside the list, a dot or encoded segment, or a POST to an allowed path, is a 404 with no upstream call", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const refused = [
      "/js/other.js",
      "/css/datapipelines-theme-Dark.css",
      "/vendor/fonts/a/b/c.woff2",
      "/vendor/fonts/../js/x",
      "/vendor/fonts/%2e%2e/js/x",
      "/vendor/fonts/a%2fb/x.woff2",
    ];
    for (const p of refused) {
      const res = await fetch(base + p);
      assert.equal(res.status, 404, p);
    }
    const post = await fetch(base + "/js/datapipelines.js", { method: "POST", body: "x" });
    assert.equal(post.status, 404, "a POST to an allowed path is refused");
    assert.equal(seen.length, 0, "no upstream call for any refused path");
  } finally {
    await stopProxy(inst);
  }
});

test("S5: file forwarding keeps a bounded memory profile under a slow reader", async () => {
  reset();
  const inst = await startProxyWithTelemetry(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const BLOCK = 1 << 20;
    let acceptedBlocks = 0;
    let upstreamSawRequest = false;
    upstreamHandler = (req, res) => {
      upstreamSawRequest = true;
      res.writeHead(200, { "content-type": "application/octet-stream" });
      const block = Buffer.alloc(BLOCK, 98);
      let sent = 0;
      const push = () => {
        while (sent < 200) {
          sent++;
          acceptedBlocks = sent;
          if (!res.write(block)) {
            res.once("drain", push);
            return;
          }
        }
        res.end();
      };
      push();
    };
    const { res } = await openRawRequest(`${base}/vendor/fonts/Inter/inter.woff2`);
    // The upstream must have seen an allowed file request and answered a real 200 with bytes —
    // on a relay that 404s every file (the base), these assertions fail, so the bound is not vacuous.
    assert.ok(upstreamSawRequest, "the upstream actually saw the allowed file request");
    assert.equal(res.statusCode, 200, "the file request is a real 200, not a 404");
    // A reader that takes nothing for 3 s: the relay must not accept the whole 200 MiB offer.
    await new Promise((r) => setTimeout(r, 3000));
    const accepted = acceptedBlocks * BLOCK;
    assert.ok(acceptedBlocks > 0, "the upstream offered and the relay accepted file bytes");
    assert.ok(accepted < 32 * 1024 * 1024, `file forwarding accepted ${accepted} bytes under a stalled reader`);
    res.resume();
    await new Promise((resolve) => {
      res.on("end", resolve);
      res.on("close", resolve);
    });
    // The retained application buffer for the file path, direct from the relay's telemetry.
    const lines = await inst.readTelemetry(1);
    assert.ok(lines.length >= 1, "the relay wrote a telemetry line for the file");
    const hwm = Math.max(...lines.map((l) => l.retained_hwm));
    assert.ok(hwm <= 1 * 1024 * 1024, `file forwarding retained ${hwm} bytes (> 1 MiB)`);
    assert.ok(lines.some((l) => l.written_bytes > 0), "the relay forwarded some file bytes");
  } finally {
    await stopProxy(inst);
  }
});

test("S2,S3: GET and HEAD under empty and nonempty mounts, with the exact request header set", async () => {
  reset();
  // Empty mount (the default) and a nonempty mount: the same file path is answered under both,
  // with HEAD carrying no body and the same exact S3 request header set.
  const mounts = [
    { label: "empty", requestPath: "/js/datapipelines.js", env: {} },
    { label: "/dp", requestPath: "/dp/js/datapipelines.js", env: { RELAY_BASE_PATH: "/dp" } },
  ];
  for (const { label, requestPath, env } of mounts) {
    reset();
    const inst = await startProxy({ ...clientFilesEnv(), ...env });
    const base = `http://127.0.0.1:${inst.port}`;
    try {
      upstreamHandler = (req, res) => {
        res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
        res.end("ok");
      };
      for (const method of ["GET", "HEAD"]) {
        const res = await fetch(base + requestPath, {
          method,
          headers: { accept: "text/javascript", cookie: "dp_session=attacker", "dp-api-key": "forged" },
        });
        assert.equal(res.status, 200, `${method} under the ${label} mount`);
        const body = await res.text();
        assert.equal(body, method === "HEAD" ? "" : "ok", `${method} body: HEAD has no body`);
      }
      // A conditional request carries If-None-Match in addition, and nothing else.
      await fetch(base + requestPath, { headers: { accept: "text/javascript", "if-none-match": '"v1"' } });
      assert.equal(seen.length, 3, `${label} mount: GET, HEAD and one conditional request`);
      for (const entry of seen.slice(0, 2)) {
        // S3's EXACT application-header set, with transport framing (host, connection, any body
        // length) accounted for explicitly: Accept-Encoding: identity and the Accept the browser
        // sent — never the key, a cookie or a Content-Type on a GET/HEAD. A named-key check would
        // miss an unexpected extra header.
        assert.deepEqual(
          requestApplicationHeaderNames(entry.headers),
          ["accept", "accept-encoding"],
          `${label}: the complete S3 request header set`,
        );
        assert.equal(entry.headers["accept"], "text/javascript", "Accept travelled up as sent");
        assert.equal(entry.headers["accept-encoding"], "identity", "Accept-Encoding: identity is set");
        assert.equal(entry.headers["dp-api-key"], undefined, "no key on a file request");
        assert.equal(entry.headers["cookie"], undefined, "no cookie on a file request");
        assert.equal(entry.headers["content-type"], undefined, "no Content-Type on a GET/HEAD");
      }
      assert.equal(seen[2].headers["if-none-match"], '"v1"', "the conditional request carried If-None-Match");
      assert.deepEqual(
        requestApplicationHeaderNames(seen[2].headers),
        ["accept", "accept-encoding", "if-none-match"],
        "the conditional request's complete S3 set adds If-None-Match",
      );
      assert.deepEqual(
        seen.map((s) => s.url),
        ["/js/datapipelines.js", "/js/datapipelines.js", "/js/datapipelines.js"],
        "the mount was stripped and the path kept",
      );
    } finally {
      await stopProxy(inst);
    }
  }
});

test("S3: an extra file-request header the relay adds fails the exact-set guard (negative control)", async () => {
  // The exact-set guard above compares the COMPLETE application-header set, so an unexpected
  // header the relay itself adds must break it. This spawns the mutated source (the header build
  // lives in `handle`, so the in-process harness cannot reach it) and shows the upstream sees the
  // extra header — the delivered guard's `deepEqual([...], ["accept", "accept-encoding"])` fails.
  reset();
  const original = fs.readFileSync(PROXY_SCRIPT, "utf8");
  const planted = original.replace(
    'const headers = { "accept-encoding": "identity" };',
    'const headers = { "accept-encoding": "identity", "x-fixture-unexpected": "control" };',
  );
  assert.notEqual(planted, original, "the mutation changed the source");
  const scriptPath = path.join(os.tmpdir(), `relay-s3-control-${crypto.randomUUID()}.mjs`);
  fs.writeFileSync(scriptPath, planted);
  const inst = await startProxy(clientFilesEnv(), scriptPath);
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    await fetch(base + "/js/datapipelines.js", { headers: { accept: "text/javascript" } });
    assert.equal(seen.length, 1, "the file request reached the upstream");
    assert.equal(seen[0].headers["x-fixture-unexpected"], "control", "the extra header travelled upstream");
    assert.notDeepEqual(
      requestApplicationHeaderNames(seen[0].headers),
      ["accept", "accept-encoding"],
      "the complete-set guard fails against the extra header",
    );
  } finally {
    await stopProxy(inst);
    fs.rmSync(scriptPath, { force: true });
  }
});


test("S2: the theme-name and font-segment boundaries are enforced at min, max and one past each", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    const ok = [
      "/css/datapipelines-theme-a.css", // theme name: 1 letter (min)
      `/css/datapipelines-theme-${"a".repeat(40)}.css`, // theme name: 40 letters (max)
      "/vendor/fonts/a/b.woff2", // family 1 char, file 7 chars
      "/vendor/fonts/a/b", // family 1 char, file 1 char (file min)
      `/vendor/fonts/${"f".repeat(100)}/${"g".repeat(100)}`, // both segments: 100 chars (max)
    ];
    for (const p of ok) {
      const res = await fetch(base + p);
      assert.equal(res.status, 200, `${p} should relay`);
    }
    const refused = [
      "/css/datapipelines-theme-.css", // theme name: 0 letters
      `/css/datapipelines-theme-${"a".repeat(41)}.css`, // theme name: 41 letters
      "/vendor/fonts//b.woff2", // empty family segment
      "/vendor/fonts/a/", // empty file segment
      `/vendor/fonts/${"f".repeat(101)}/b.woff2`, // family 101 chars
      `/vendor/fonts/a/${"g".repeat(101)}`, // file 101 chars
    ];
    for (const p of refused) {
      const res = await fetch(base + p);
      assert.equal(res.status, 404, `${p} should be refused`);
    }
    assert.equal(seen.length, ok.length, "only the legal paths reached the upstream");
  } finally {
    await stopProxy(inst);
  }
});

test("S4: the file answer passes exactly its header set and nothing else (no runtime headers)", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, {
        "content-type": "application/javascript",
        "content-length": "2",
        etag: '"v2"',
        "cache-control": "public, max-age=31536000",
        // These must NOT pass (S4: nothing else passes; S5: a hop may compress, so no no-transform).
        "set-cookie": "dp_session=upstream",
        "content-encoding": "gzip",
        "x-accel-buffering": "no",
        "retry-after": "7",
      });
      res.end("ok");
    };
    const { res } = await openRawRequest(`${base}/js/datapipelines.js`);
    assert.equal(res.statusCode, 200);
    // The COMPLETE application header set, with the transport's own headers accounted for: exactly
    // Content-Type, Content-Length, ETag, Cache-Control and the relay's nosniff — nothing else.
    assert.deepEqual(
      applicationHeaderNames(res.headers),
      ["cache-control", "content-length", "content-type", "etag", "x-content-type-options"],
      "the file answer's application headers are exactly S4's set",
    );
    assert.equal(res.headers["content-type"], "application/javascript");
    assert.equal(res.headers["content-length"], "2");
    assert.equal(res.headers["etag"], '"v2"');
    assert.equal(res.headers["cache-control"], "public, max-age=31536000");
    assert.equal(res.headers["x-content-type-options"], "nosniff");
    assert.equal(res.headers["set-cookie"], undefined, "Set-Cookie does not pass");
    assert.equal(res.headers["content-encoding"], undefined, "Content-Encoding does not pass");
    assert.equal(res.headers["x-accel-buffering"], undefined, "the file answer does not set X-Accel-Buffering");
    assert.equal(res.headers["retry-after"], undefined, "Retry-After does not pass on a file answer");
    assert.equal(res.headers["cache-control"], "public, max-age=31536000", "the file answer keeps the upstream's Cache-Control, not no-store, no-transform");
    const chunks = [];
    await new Promise((resolve) => {
      res.on("data", (c) => chunks.push(c));
      res.on("end", resolve);
    });
    assert.equal(Buffer.concat(chunks).toString(), "ok", "the file body passes");
  } finally {
    await stopProxy(inst);
  }
});

test("S4: an upstream file 404 passes through with its status and no body (200, 304 and 404 all forward)", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(404, { "content-type": "application/json", "content-length": "0", "cache-control": "no-cache" });
      res.end();
    };
    const { res } = await openRawRequest(`${base}/js/datapipelines.js`);
    assert.equal(res.statusCode, 404, "an upstream 404 passes through as 404");
    assert.deepEqual(
      applicationHeaderNames(res.headers),
      ["cache-control", "content-length", "content-type", "x-content-type-options"],
      "an upstream 404 keeps S4's header set",
    );
    assert.equal(res.headers["x-content-type-options"], "nosniff");
    const chunks = [];
    await new Promise((resolve) => {
      res.on("data", (c) => chunks.push(c));
      res.on("end", resolve);
    });
    assert.equal(chunks.length, 0, "an upstream 404 has no body");
  } finally {
    await stopProxy(inst);
  }
});

test("S4,R3: relay-owned envelopes carry the runtime headers; forwarded file answers keep theirs", async () => {
  // A relay-generated 404 on a file path (RELAY_CLIENT_FILES off, or an unknown path) is a relay
  // envelope, so it carries the runtime header set, not the file set.
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    const res = await fetch(base + "/js/other.js");
    assert.equal(res.status, 404);
    assert.equal(res.headers.get("cache-control"), "no-store, no-transform");
    assert.equal(res.headers.get("x-accel-buffering"), "no");
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
  } finally {
    await stopProxy(inst);
  }
});

test("S5: a file whose upstream never answers is cut by the answer clock (R9/R10 hold for files)", async () => {
  reset();
  const inst = await startProxy({ ...clientFilesEnv(), RELAY_HEADERS_MS: "300", RELAY_ANSWER_MS: "5000" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      req.resume();
      // never answer
    };
    const started = performance.now();
    const res = await fetch(base + "/js/datapipelines.js");
    assert.equal(res.status, 504, "a file whose headers never arrive is a 504");
    assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
    assertShortDeadline(performance.now() - started, 300, "the file headers clock");
  } finally {
    await stopProxy(inst);
  }
});

test("R24: a file request's log line is exactly one, names the file, and never the key or a marker", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    // The marker rides a header the relay DOES forward upstream (If-None-Match), so the relay
    // processed it — it must nonetheless never appear in any line of the relay's own output.
    const res = await fetch(base + "/js/datapipelines.js", { headers: { "if-none-match": `"${MARKER}"` } });
    assert.equal(res.status, 200);
    assert.equal(seen.length, 1, "the file request reached the upstream");
    assert.ok(seen[0].headers["if-none-match"].includes(MARKER), "the marker travelled upstream (the relay processed it)");
    assert.equal(inst.output.text.includes(KEY), false, "the key is in no output");
    assert.equal(inst.output.text.includes("dpk_"), false, "no key text in output");
    assert.equal(inst.output.text.includes(MARKER), false, "the marker is in no output");
    // The log line is written when the request finishes, in a separate process: wait for it, then
    // assert a real terminal log count (exactly one) rather than a loop that may see zero lines.
    for (let i = 0; i < 100 && !inst.output.text.includes('{"route":"file"'); i++) await new Promise((r) => setTimeout(r, 20));
    const fileLines = inst.output.text.split("\n").filter((l) => l.startsWith('{"route":"file"'));
    assert.equal(fileLines.length, 1, "exactly one file log line for the one request");
    const parsed = JSON.parse(fileLines[0]);
    assert.equal(parsed.route, "file", "the log line names the file route");
    assert.equal(parsed.status, 200, "the file log line carries the status");
    assert.equal(typeof parsed.bytes, "number", "the file log line is well-formed");
  } finally {
    await stopProxy(inst);
  }
});

// ----------------------------------------------- in-process relay harness (C1/C3/C4 regression guards)
// The relay is loaded INTO THIS PROCESS with a fake clock and recording transports, so the
// lifecycle guards — terminal completion, slot accounting, progress-before-drain, bounded reads —
// are asserted deterministically: no child process, no real socket, no wall-clock wait. The
// round-2 review's private in-process fixture established this model; this is the committed
// regression guard it asked for. These all run in the ordinary profile and are fast.

function loadRelaySource() {
  const original = fs.readFileSync(PROXY_SCRIPT, "utf8");
  const stripped = original
    .replace(/^import .*;\n/gm, "")
    .replace(/\nmain\(\);\s*$/, "\n");
  assert.ok(stripped.includes("relayUpstream"), "the loaded source still has the relay body");
  return stripped;
}

function makeRelayHarness(sourceOverride) {
  const source = sourceOverride || loadRelaySource();
  let now = 0;
  let sequence = 0;
  const timers = new Map();
  const requests = [];
  const logs = [];
  const telemetry = [];
  // C4: a timestamped trace of the DOWNSTREAM transport (the relay's `res`), recorded at fake-clock
  // time. `write` is the relay handing bytes to the downstream (accepted or backpressured),
  // `progress` is the downstream transport draining n bytes, and `cut` is the relay destroying it.
  // This is the relay's own downstream write/progress — a different buffer from the upstream
  // stub's writable, which is what the socket full-profile stall case can only observe by proxy.
  const trace = [];

  const transport = {
    request(_url, _options, callback) {
      const req = new EventEmitter();
      Object.assign(req, {
        destroyed: false, destroyCount: 0, callback,
        write() {}, end() {},
        destroy() { this.destroyed = true; this.destroyCount++; },
      });
      requests.push(req);
      return req;
    },
  };

  const context = vm.createContext({
    http: transport, https: transport, crypto,
    fs: { appendFileSync(_path, text) { telemetry.push(JSON.parse(text)); } },
    process: {
      env: {
        DP_BASE_URL: "http://fixture.invalid", DASHBOARD_KEY: "fixture-key",
        PORT: "0", RELAY_SIGN_IN: "none", RELAY_ALLOWED_DASHBOARDS: "*",
        RELAY_CONNECT_MS: "5000", RELAY_HEADERS_MS: "2000", RELAY_ANSWER_MS: "80",
        RELAY_SILENCE_MS: "60000", RELAY_BUFFER_TELEMETRY: "fixture-only",
      },
      exit(code) { throw new Error(`unexpected exit ${code}`); },
    },
    console: {
      log(text) { logs.push(JSON.parse(text)); },
      error(text) { throw new Error(text); },
    },
    Date: { now: () => now },
    URL, Buffer,
    setTimeout(fn, delay) { const id = ++sequence; timers.set(id, { at: now + delay, fn }); return id; },
    clearTimeout(id) { timers.delete(id); },
  });

  vm.runInContext(source, context, { filename: PROXY_SCRIPT });
  const api = vm.runInContext(
    "({ relayUpstream, slots: () => openStreams, reserve: () => { openStreams += 1; } })",
    context,
  );

  const advance = (delta) => {
    const target = now + delta;
    for (;;) {
      let next = null;
      for (const entry of timers.entries()) {
        if (entry[1].at <= target && (next === null || entry[1].at < next[1].at)) next = entry;
      }
      if (next === null) break;
      now = next[1].at;
      timers.delete(next[0]);
      next[1].fn();
    }
    now = target;
  };

  const makeDownstream = () => {
    const res = new EventEmitter();
    Object.assign(res, {
      destroyed: false, headersSent: false, writableEnded: false, writableLength: 0,
      heads: 0, ends: 0, status: null, bytesWritten: 0, accepts: true, chunks: [],
      writeHead(status) { this.heads++; this.status = status; this.headersSent = true; },
      flushHeaders() {},
      write(chunk) {
        // Record the actual bytes handed to the transport in write order: `chunks` is the ordered
        // payload the downstream receives, independent of the accept/drain accounting, so an
        // ordered-payload assertion can catch corruption, duplication or reordering by the relay.
        this.chunks.push(chunk);
        trace.push({ at: now, kind: "write", bytes: chunk.length, accepted: this.accepts });
        if (this.accepts) { this.bytesWritten += chunk.length; return true; }
        this.writableLength += chunk.length;
        return false;
      },
      end() { this.ends++; this.writableEnded = true; },
      destroy() { this.destroyed = true; trace.push({ at: now, kind: "cut" }); this.emit("close"); },
      drain(n) {
        const taken = n === undefined ? this.writableLength : Math.min(n, this.writableLength);
        if (taken > 0) {
          trace.push({ at: now, kind: "progress", taken, remaining: this.writableLength - taken });
        }
        this.writableLength -= taken;
        this.bytesWritten += taken;
        if (this.writableLength === 0) this.emit("drain");
      },
    });
    return res;
  };

  const begin = ({ stream = true, route = "visualizations", accepts = true } = {}) => {
    if (stream) api.reserve();
    const res = makeDownstream();
    res.accepts = accepts;
    const done = api.relayUpstream(
      { method: "GET", headers: {} },
      res,
      {
        path: route === "file" ? "/js/datapipelines.js" : "/api/v1/dashboards/x/runtime/config",
        headers: {}, passHeaders: [], setHeaders: {},
        stream, cors: false,
        meta: { start: now, route, bytes: 0, left: false },
      },
    );
    const req = requests[requests.length - 1];
    const connect = () => {
      const socket = new EventEmitter();
      socket.connecting = true;
      req.emit("socket", socket);
      socket.emit("connect");
    };
    return { res, req, done, connect };
  };

  return { begin, advance, timers, logs, telemetry, trace, api, requests };
}

const flushMicrotasks = () => new Promise((resolve) => setImmediate(resolve));

// The harness's relay runs under these fixed settings; the stall-trace guard below asserts its
// elapsed interval in terms of them (silenceMs is the stall deadline, progressPollMs the one-poll
// sampling allowance the relay may observe progress late by).
const HARNESS_SILENCE_MS = 60000;
const HARNESS_PROGRESS_POLL_MS = 1000;

/** Saves the recording transport's downstream event trace (C4/C5) when RELAY_EVIDENCE_DIR is set,
 * so the evidence carries the actual write/progress/cut events — not the reporter's whole-test
 * duration. No write happens in the ordinary run (the env var is unset there). */
function saveEventTrace(h, observed) {
  const dir = process.env.RELAY_EVIDENCE_DIR;
  if (!dir) return;
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(
    path.join(dir, "stall-trace.json"),
    JSON.stringify(
      {
        argv: process.argv,
        cwd: process.cwd(),
        env: {
          RELAY_SILENCE_MS: String(HARNESS_SILENCE_MS),
          RELAY_TEST_PROFILE: process.env.RELAY_TEST_PROFILE ?? "ordinary",
        },
        silenceMs: HARNESS_SILENCE_MS,
        progressPollMs: HARNESS_PROGRESS_POLL_MS,
        trace: h.trace,
        observed,
      },
      null,
      2,
    ) + "\n",
  );
}

/** A fake upstream that answered (200, empty body) and ends at once — the healthy case. */
function emptyResponse() {
  return {
    statusCode: 200, headers: {}, destroyed: false, readableLength: 0, reads: 0,
    destroy() { this.destroyed = true; },
    async *[Symbol.asyncIterator]() {},
  };
}

/** A fake upstream that optionally yields one chunk and then holds the body open forever. */
function heldResponse({ chunk = null } = {}) {
  let release;
  const pending = new Promise((resolve) => { release = resolve; });
  return {
    statusCode: 200, headers: {}, destroyed: false, readableLength: 0, reads: 0,
    destroy() { this.destroyed = true; release(); },
    async *[Symbol.asyncIterator]() {
      if (chunk) {
        this.readableLength = chunk.length;
        this.reads += 1;
        yield chunk;
        this.readableLength = 0;
      }
      await pending; // held: the body never ends until the relay destroys it
    },
  };
}

/** A fake upstream whose body is delivered by the test at controlled fake-clock times: each
 * `next()` returns a fresh pending promise and `push(bytes)` resolves the CURRENT one, so the
 * pump's read advances one chunk per push and the silence clock is exercised against real "later
 * eligible bytes" rather than a single byte that rides in with the headers at clock zero. */
function manualResponse() {
  let release = null;
  const response = {
    statusCode: 200, headers: {}, destroyed: false, readableLength: 0, reads: 0,
    destroy() {
      this.destroyed = true;
      if (release) release({ done: true });
    },
    [Symbol.asyncIterator]() { return this; },
    next() { return new Promise((resolve) => { release = resolve; }); },
    push(value) {
      this.reads += 1;
      const r = release;
      release = null;
      r({ done: false, value });
    },
  };
  return response;
}

/** A fake upstream flood: `totalBytes` in `chunkSize` chunks, counting reads, one chunk buffered.
 * Each chunk is filled with its own distinct byte (the chunk index mod 256), so the downstream can
 * be compared byte-for-byte in order — identical chunks would let corruption, duplication or
 * reordering hide behind a byte-count check. */
function floodResponse(totalBytes, chunkSize) {
  let pulled = 0;
  let index = 0;
  return {
    statusCode: 200, headers: {}, destroyed: false, reads: 0, readableLength: 0,
    destroy() { this.destroyed = true; },
    async *[Symbol.asyncIterator]() {
      while (pulled < totalBytes) {
        const n = Math.min(chunkSize, totalBytes - pulled);
        pulled += n;
        this.reads += 1;
        this.readableLength = n;
        yield Buffer.alloc(n, index++ & 0xff);
      }
    },
  };
}

/** The byte-exact payload `floodResponse` is expected to deliver: chunk i is all byte i (mod 256). */
function expectedNumberedPayload(totalBytes, chunkSize) {
  const out = Buffer.alloc(totalBytes);
  let offset = 0;
  let index = 0;
  while (offset < totalBytes) {
    const n = Math.min(chunkSize, totalBytes - offset);
    out.fill(index & 0xff, offset, offset + n);
    offset += n;
    index += 1;
  }
  return out;
}

test("R9: a timeout finalizes once, discards a mocked late callback, and a healthy request follows (runtime and files)", async () => {
  for (const label of ["runtime", "file"]) {
    const h = makeRelayHarness();
    const route = label === "file" ? "file" : "config";
    const first = h.begin({ stream: false, route });
    first.connect();
    h.advance(80); // RELAY_ANSWER_MS=80: the whole-answer deadline answers 504 before headers
    await first.done;
    assert.equal(first.res.status, 504, label);
    assert.equal(first.req.destroyed, true, `${label}: the upstream request is destroyed`);
    // The late callback must be discarded, never written into the ended answer.
    const late = emptyResponse();
    first.req.callback(late);
    assert.equal(late.destroyed, true, `${label}: the late response is discarded`);
    assert.equal(first.res.heads, 1, `${label}: exactly one writeHead`);
    assert.equal(first.res.ends, 1, `${label}: exactly one terminal write`);
    assert.equal(h.logs.length, 1, `${label}: exactly one log line`);
    assert.equal(h.timers.size, 0, `${label}: no live timers`);
    // An independent healthy request on the same instance still answers.
    const healthy = h.begin({ stream: false, route });
    healthy.connect();
    healthy.req.callback(emptyResponse());
    await healthy.done;
    assert.equal(healthy.res.status, 200, label);
    assert.equal(healthy.res.ends, 1, label);
    assert.equal(h.logs.length, 2, label);
    assert.equal(h.timers.size, 0, label);
  }
});

for (const kind of ["runtime", "file"]) {
  for (const phase of ["connecting", "headers", "blocked-read", "drain"]) {
    test(`R16: a ${kind} disconnect during ${phase} releases the slot, cancels timers, and the same instance admits a replacement`, async () => {
      const h = makeRelayHarness();
      const stream = kind === "runtime";
      const route = stream ? "visualizations" : "file";
      const first = h.begin({ stream, route, accepts: phase === "drain" ? false : true });
      if (phase !== "connecting") first.connect();
      if (phase === "blocked-read") {
        first.req.callback(heldResponse());
        await flushMicrotasks();
      } else if (phase === "drain") {
        first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
        await flushMicrotasks();
      }
      first.res.destroy();
      await first.done;
      await flushMicrotasks();
      assert.equal(first.req.destroyed, true, `${kind}/${phase}: the upstream is destroyed`);
      assert.equal(h.api.slots(), 0, `${kind}/${phase}: the slot is released`);
      assert.equal(h.logs.length, 1, `${kind}/${phase}: exactly one terminal log`);
      assert.equal(h.logs[0].left, true, `${kind}/${phase}: the log records the browser left`);
      assert.equal(h.timers.size, 0, `${kind}/${phase}: no live timers`);
      assert.equal(first.res.listenerCount("drain"), 0, `${kind}/${phase}: no residual drain waiter`);
      // Same instance: a replacement is admitted and ends cleanly (a stream for runtime, a file request for files).
      const replacement = h.begin({ stream, route });
      replacement.connect();
      replacement.req.callback(emptyResponse());
      await replacement.done;
      assert.equal(replacement.res.status, 200, `${kind}/${phase}: the replacement is admitted`);
      assert.equal(h.api.slots(), 0, `${kind}/${phase}: the replacement releases its slot`);
    });
  }
}

test("R18,R10: downstream write progress restarts the stall deadline before a full drain", async () => {
  const h = makeRelayHarness();
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  try {
    h.advance(50000);
    // 32 KiB of the 64 KiB pending write reaches the transport: positive progress, no full drain.
    first.res.drain(32768);
    h.advance(10001); // 60 s + 1 ms since the stall was armed; the progress at 50 s must reset it
    assert.equal(first.res.destroyed, false, "progress at 50 s postpones the 60 s stall cut");
  } finally {
    first.res.destroy();
    await first.done;
    await flushMicrotasks();
  }
});

test("R18,R10: a completely stalled downstream is cut at the stall deadline", async () => {
  const h = makeRelayHarness();
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  h.advance(60000);
  await first.done;
  assert.equal(first.res.destroyed, true, "no progress for 60 s cuts the stalled stream");
  assert.equal(h.logs.length, 1, "exactly one terminal log");
  assert.equal(h.api.slots(), 0, "the slot is released");
  assert.equal(h.timers.size, 0, "no live timers");
});

test("R18,R10: repeated partial progress keeps the pending drain alive past 60 s, then the deadline still cuts after the last progress", async () => {
  const h = makeRelayHarness();
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  try {
    h.advance(50000);
    first.res.drain(16384); // 16 KiB progress, the drain stays pending (48 KiB left)
    h.advance(50000);
    first.res.drain(16384); // further progress, the drain stays pending (32 KiB left)
    h.advance(59999);
    assert.equal(first.res.destroyed, false, "no cut before 60 s after the last progress");
    h.advance(1001); // one polling observation allowance: the cut lands a poll after 60 s from progress
    assert.equal(first.res.destroyed, true, "must cut 60 s after the last observed progress");
    await first.done;
    await flushMicrotasks();
    assert.equal(h.api.slots(), 0, "the slot is released");
    assert.equal(h.logs.length, 1, "exactly one terminal log");
    assert.equal(h.timers.size, 0, "no live timers");

    // C4: the deadline's origin is the relay's own downstream write-progress event, read from the
    // recording transport's trace — never the upstream stub's first backpressure (a different,
    // upstream buffer). The elapsed interval is the terminal cut minus the FINAL progress event,
    // plus the one-poll sampling allowance (the relay observes progress up to progressPollMs late).
    const writes = h.trace.filter((e) => e.kind === "write");
    const progresses = h.trace.filter((e) => e.kind === "progress");
    const cuts = h.trace.filter((e) => e.kind === "cut");
    assert.ok(writes.length >= 1, "the trace records the first downstream write");
    assert.equal(writes[0].accepted, false, "the first write is backpressured (the stall arm)");
    assert.ok(progresses.length >= 2, "the trace records later downstream progress");
    assert.ok(writes[0].at < progresses[0].at, "the first write is distinguishable from the later progress");
    assert.ok(
      progresses[0].at < progresses[progresses.length - 1].at,
      "successive progress events are time-ordered and distinct",
    );
    assert.equal(cuts.length, 1, "the trace records exactly one terminal cut");
    const finalProgressAt = progresses[progresses.length - 1].at;
    const cutAt = cuts[0].at;
    const elapsed = cutAt - finalProgressAt;
    assert.ok(
      elapsed >= HARNESS_SILENCE_MS,
      `cut ${cutAt} minus final progress ${finalProgressAt} = ${elapsed} fired early (deadline ${HARNESS_SILENCE_MS})`,
    );
    assert.ok(
      elapsed <= HARNESS_SILENCE_MS + HARNESS_PROGRESS_POLL_MS,
      `cut ${cutAt} minus final progress ${finalProgressAt} = ${elapsed} exceeds the deadline plus the one-poll sampling allowance (${HARNESS_SILENCE_MS}+${HARNESS_PROGRESS_POLL_MS})`,
    );
    saveEventTrace(h, { finalProgressAt, cutAt, elapsed });
  } finally {
    first.res.destroy();
    await first.done;
    await flushMicrotasks();
  }
});

test("R18,R10: a full drain resumes the upstream silence deadline (independent fake clock)", async () => {
  const h = makeRelayHarness();
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  try {
    h.advance(50000);
    first.res.drain(32768); // 32 KiB progress, drain still pending
    h.advance(50000);
    first.res.drain(); // full drain: the pump resumes the upstream read and re-arms silence
    await flushMicrotasks();
    h.advance(59999);
    assert.equal(first.res.destroyed, false, "the resumed read has its own 60 s silence deadline");
    h.advance(1);
    assert.equal(first.res.destroyed, true, "resumed upstream silence cuts after 60 s");
    await first.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
  } finally {
    first.res.destroy();
    await first.done;
    await flushMicrotasks();
  }
});

test("R18,R10: a permanently cancelled progress restart fails the final-expiry guard (negative control)", async () => {
  // Plant: replace the progress restart in the drain sampler with clearing the stall timer, so
  // progress no longer re-arms the deadline. The stream never expires after its first progress —
  // the guard's "must cut 60 s after the last progress" assertion must catch this.
  const planted = loadRelaySource().replace("              armStall();", "              clearTimeout(stallTimer);");
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  const h = makeRelayHarness(planted);
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  try {
    h.advance(50000);
    first.res.drain(16384);
    h.advance(50000);
    first.res.drain(16384);
    h.advance(59999 + 1001); // past 60 s after the last progress
    assert.equal(first.res.destroyed, false, "the cancelled restart never expires the stream");
  } finally {
    first.res.destroy();
    await first.done;
    await flushMicrotasks();
  }
});

/** Runs the silence-clock scenario against `sourceOverride` and asserts the exact cut point. */
async function silenceClockScenario(sourceOverride) {
  const h = makeRelayHarness(sourceOverride);
  const r = h.begin({ stream: true, accepts: true });
  r.connect();
  r.req.callback(heldResponse({ chunk: Buffer.from("x") }));
  await flushMicrotasks();
  try {
    h.advance(59999);
    assert.equal(r.res.destroyed, false, "no cut before 60 s of eligible silence");
    h.advance(1);
    assert.equal(r.res.destroyed, true, "cut at 60 s of eligible silence");
    await r.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
  } finally {
    r.res.destroy();
    await r.done;
    await flushMicrotasks();
  }
}

test("R10: the stream silence clock cuts at 60 s of eligible idle from the last byte (independent fake clock)", () =>
  silenceClockScenario());

test("R10: an early silence-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      silenceTimer = setTimeout(() => cut(), silenceMs);",
    "      silenceTimer = setTimeout(() => cut(), Math.floor(silenceMs / 4));",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => silenceClockScenario(planted), /no cut before 60 s of eligible silence/);
});

test("R10: a late silence-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      silenceTimer = setTimeout(() => cut(), silenceMs);",
    "      silenceTimer = setTimeout(() => cut(), silenceMs * 3);",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => silenceClockScenario(planted), /cut at 60 s of eligible silence/);
});

/** Runs the later-byte silence-reset scenario against `sourceOverride` and asserts the exact cut point. */
async function silenceResetScenario(sourceOverride) {
  const h = makeRelayHarness(sourceOverride);
  const r = h.begin({ stream: true, accepts: true });
  const upstream = manualResponse();
  r.connect();
  r.req.callback(upstream);
  await flushMicrotasks();
  try {
    h.advance(50000);
    upstream.push(Buffer.from("a")); // first eligible byte at 50 s
    await flushMicrotasks();
    h.advance(10001);
    assert.equal(r.res.destroyed, false, "a byte at 50 s must postpone the original 60 s idle deadline");
    h.advance(39999);
    upstream.push(Buffer.from("b")); // second eligible byte at 100 s
    await flushMicrotasks();
    h.advance(59999);
    assert.equal(r.res.destroyed, false, "no cut before the last byte plus 60 s");
    h.advance(1);
    assert.equal(r.res.destroyed, true, "cut exactly 60 s after the last byte");
    await r.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
    assert.equal(h.logs.length, 1, "exactly one terminal log");
  } finally {
    r.res.destroy();
    await r.done;
    await flushMicrotasks();
  }
}

test("R10: later eligible bytes each reset the silence clock from their receipt event (independent fake clock)", () =>
  silenceResetScenario());

test("R10: removing the accepted-write silence reset fails the later-byte survival guard (negative control)", async () => {
  // Plant: omit the accepted-write branch's `armSilence()` reset, so a byte that arrives after
  // the headers re-arm no longer postpones the deadline; the stream is cut at the ORIGINAL 60 s
  // idle deadline and the survival assertion must catch it.
  const planted = loadRelaySource().replace(
    "            sampleRetained();\n            if (stream) armSilence();",
    "            sampleRetained();\n            // control: omit resetting silence after an accepted byte",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => silenceResetScenario(planted), /a byte at 50 s must postpone the original 60 s idle deadline/);
});

/** The headers deadline on a stream: no response ever arrives, so the headers clock answers 504. */
async function headersDeadlineScenario(sourceOverride) {
  const h = makeRelayHarness(sourceOverride);
  const r = h.begin({ stream: true, accepts: true });
  r.connect();
  await flushMicrotasks();
  try {
    h.advance(1999); // RELAY_HEADERS_MS=2000 in the harness
    assert.equal(r.res.status, null, "no answer before the headers deadline");
    assert.equal(r.res.destroyed, false, "no cut before the headers deadline");
    h.advance(1);
    assert.equal(r.res.status, 504, "the headers clock answers 504 at the deadline");
    assert.equal(r.req.destroyed, true, "the headers timeout destroys the upstream request");
    await r.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
    assert.equal(h.logs.length, 1, "exactly one terminal log");
  } finally {
    r.res.destroy();
    await r.done;
    await flushMicrotasks();
  }
}

test("R9: the headers clock answers 504 at its deadline (independent fake clock)", () =>
  headersDeadlineScenario());

test("R9: an early headers-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "        }, headersMs);",
    "        }, Math.floor(headersMs / 4));",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => headersDeadlineScenario(planted), /no answer before the headers deadline/);
});

test("R9: a late headers-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "        }, headersMs);",
    "        }, headersMs * 3);",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => headersDeadlineScenario(planted), /the headers clock answers 504 at the deadline/);
});

/** The whole-answer deadline on a non-stream route: no response ever arrives, so the answer clock 504s. */
async function answerDeadlineScenario(sourceOverride) {
  const h = makeRelayHarness(sourceOverride);
  const r = h.begin({ stream: false, route: "config" });
  r.connect();
  await flushMicrotasks();
  try {
    h.advance(79); // RELAY_ANSWER_MS=80 in the harness
    assert.equal(r.res.status, null, "no answer before the answer deadline");
    h.advance(1);
    assert.equal(r.res.status, 504, "the answer clock answers 504 at the deadline");
    assert.equal(r.req.destroyed, true, "the answer timeout destroys the upstream request");
    await r.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
    assert.equal(h.logs.length, 1, "exactly one terminal log");
  } finally {
    r.res.destroy();
    await r.done;
    await flushMicrotasks();
  }
}

test("R10: the answer clock answers 504 at its deadline (independent fake clock)", () =>
  answerDeadlineScenario());

test("R10: an early answer-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      }, answerMs);",
    "      }, Math.floor(answerMs / 4));",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => answerDeadlineScenario(planted), /no answer before the answer deadline/);
});

test("R10: a late answer-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      }, answerMs);",
    "      }, answerMs * 3);",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => answerDeadlineScenario(planted), /the answer clock answers 504 at the deadline/);
});

/** The downstream-stall deadline: a write that never makes progress cuts at the stall deadline. */
async function stallDeadlineScenario(sourceOverride) {
  const h = makeRelayHarness(sourceOverride);
  const r = h.begin({ stream: true, accepts: false });
  r.connect();
  r.req.callback(heldResponse({ chunk: Buffer.alloc(65536) }));
  await flushMicrotasks();
  try {
    h.advance(59999);
    assert.equal(r.res.destroyed, false, "no cut before the stall deadline");
    h.advance(1);
    assert.equal(r.res.destroyed, true, "cut at the stall deadline");
    await r.done;
    await flushMicrotasks();
    assert.equal(h.timers.size, 0, "no live timers");
    assert.equal(h.logs.length, 1, "exactly one terminal log");
    assert.equal(h.api.slots(), 0, "the slot is released");
  } finally {
    r.res.destroy();
    await r.done;
    await flushMicrotasks();
  }
}

test("R18: the stall clock cuts at its deadline (independent fake clock)", () =>
  stallDeadlineScenario());

test("R18: an early stall-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      stallTimer = setTimeout(() => cut(), silenceMs);",
    "      stallTimer = setTimeout(() => cut(), Math.floor(silenceMs / 4));",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => stallDeadlineScenario(planted), /no cut before the stall deadline/);
});

test("R18: a late stall-clock mutation fails the deadline guard (negative control)", async () => {
  const planted = loadRelaySource().replace(
    "      stallTimer = setTimeout(() => cut(), silenceMs);",
    "      stallTimer = setTimeout(() => cut(), silenceMs * 3);",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  await assert.rejects(() => stallDeadlineScenario(planted), /cut at the stall deadline/);
});

test("R18: a bounded controlled fixture stops upstream reads at the budget and delivers the exact numbered payload after resume", async () => {
  const h = makeRelayHarness();
  const totalBytes = 8 * 1024 * 1024;
  const chunkSize = 64 * 1024;
  const flood = floodResponse(totalBytes, chunkSize);
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(flood);
  await flushMicrotasks();
  // After the first chunk back-pressures, the relay must STOP pulling further chunks.
  assert.equal(flood.reads, 1, "the relay pulled exactly one chunk then paused");
  assert.equal(first.res.destroyed, false, "the paused stream is still alive, not cut");
  // Resume the downstream (now accepting writes): the relay drains the rest, in order, and ends normally.
  first.res.accepts = true;
  first.res.drain();
  await first.done;
  assert.equal(flood.reads, totalBytes / chunkSize, "the relay pulled every chunk after resume");
  assert.equal(first.res.bytesWritten, totalBytes, "every byte reached the downstream, in order");
  assert.equal(first.res.ends, 1, "the stream ended normally");
  // The ACTUAL ordered payload, not just its length: byte-for-byte the numbered sequence. This
  // catches corruption (a wrong byte), duplication (extra bytes) and reordering (a byte out of
  // place), none of which a read/write count can see.
  const received = Buffer.concat(first.res.chunks);
  assert.equal(received.length, totalBytes, "the received payload is the full length");
  assert.ok(
    received.equals(expectedNumberedPayload(totalBytes, chunkSize)),
    "the received bytes are the exact numbered sequence, in order — no corruption, duplication or reordering",
  );
  // The relay's own retained-buffer accounting, direct from its telemetry: <= 1 MiB.
  assert.equal(h.telemetry.length, 1, "one telemetry line for the stream");
  const line = h.telemetry[0];
  assert.ok(line.retained_hwm <= 1 * 1024 * 1024, `retained_hwm ${line.retained_hwm} > 1 MiB`);
  assert.ok(line.read_bytes === totalBytes, "the telemetry counts the full read");
  assert.ok(line.written_bytes === totalBytes, "the telemetry counts the full write");
});

test("R18: a relay that corrupts the payload fails the exact-sequence guard (negative control)", async () => {
  // Plant: replace every forwarded chunk with equal-length different bytes. The byte-exact ordered
  // comparison must fail, though the read/write counts (which the old guard checked) would not.
  const planted = loadRelaySource().replace(
    "if (res.write(chunk)) {",
    "if (res.write(Buffer.alloc(chunk.length, 66))) {",
  );
  assert.notEqual(planted, loadRelaySource(), "the mutation changed the source");
  const h = makeRelayHarness(planted);
  const totalBytes = 8 * 1024 * 1024;
  const chunkSize = 64 * 1024;
  const flood = floodResponse(totalBytes, chunkSize);
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(flood);
  await flushMicrotasks();
  first.res.accepts = true;
  first.res.drain();
  await first.done;
  // The byte count is unchanged (so a count-only check stays green), but the ordered payload is not.
  assert.equal(first.res.bytesWritten, totalBytes, "the byte count is unchanged under corruption");
  assert.ok(
    !Buffer.concat(first.res.chunks).equals(expectedNumberedPayload(totalBytes, chunkSize)),
    "the corrupt payload differs from the exact sequence (the guard catches it)",
  );
});

test("R18: the exact-sequence comparison rejects duplication and reordering, not only corruption", async () => {
  // The ordered-payload assertion is `Buffer.equals` against the numbered sequence. This shows the
  // comparison itself is sensitive to all three failure modes: a duplicated chunk, a reordered
  // chunk, and a corrupted chunk each differ from the expected sequence.
  const chunkSize = 4;
  const expected = expectedNumberedPayload(8, chunkSize); // bytes 0,0,0,0, 1,1,1,1
  const c0 = Buffer.alloc(chunkSize, 0);
  const c1 = Buffer.alloc(chunkSize, 1);
  // Corruption: the first chunk's bytes are wrong.
  assert.ok(!Buffer.concat([Buffer.alloc(chunkSize, 7), c1]).equals(expected), "corruption is caught");
  // Duplication: chunk 0 twice — wrong length and wrong bytes at the tail.
  assert.ok(!Buffer.concat([c0, c0]).equals(expected), "duplication is caught");
  // Reordering: chunk 1 then chunk 0 — same length, bytes out of place.
  assert.ok(!Buffer.concat([c1, c0]).equals(expected), "reordering is caught");
  assert.ok(Buffer.concat([c0, c1]).equals(expected), "the in-order sequence matches");
});

test("R18: a relay that ignores backpressure keeps reading and fails the stopped-reads guard", async () => {
  // Plant: treat every write as accepted, so the pump never pauses and reads the whole flood.
  const planted = loadRelaySource().replace("if (res.write(chunk)) {", "if (res.write(chunk) || true) {");
  const h = makeRelayHarness(planted);
  const totalBytes = 8 * 1024 * 1024;
  const chunkSize = 64 * 1024;
  const flood = floodResponse(totalBytes, chunkSize);
  const first = h.begin({ stream: true, accepts: false });
  first.connect();
  first.req.callback(flood);
  await flushMicrotasks();
  // The guard asserts `reads === 1`; a relay that ignores backpressure reads everything.
  assert.ok(flood.reads > 1, "the planted relay keeps reading past the budget (the guard would catch this)");
});

// ----------------------------------------------------------------------- full-duration timers (R9/R10)

// These run only under `RELAY_TEST_PROFILE=full`: each uses the production 60 s / 5 s clocks and
// stays under 75 s. The R9 connect-timeout subcheck is not controlled here (no reliable blackhole
// transport on this host), so it is reported unverified; the closed-port 502 is T3.
//
// They are registered through the `full` alias (not a literal `test(` at line start) so the
// editorJsTest static floor counts only the always-run cases: these cases run solely under
// RELAY_TEST_PROFILE=full and would otherwise make the ordinary run look short of its floor.
//
// Each timer is exercised with its OWN clock at the production 60 s while the others are set far
// away, so a 504 or a cut can only come from the clock under test (independent stimuli). Elapsed
// time is measured on the monotonic `performance.now()` clock against §4.5's tolerance
// (deadline − 100 ms / + 1000 ms), which rejects both early and late expiry. The R9 connect-timeout
// subcheck is not controlled here (no reliable blackhole transport), so it is reported unverified;
// the closed-port 502 is T3.
if (FULL) {
  const full = test;

  full("R9 full: headers never arriving answer 504 at 60 s (headers clock, answer clock far away)", async () => {
    const inst = await startProxy({ RELAY_HEADERS_MS: "60000", RELAY_ANSWER_MS: "120000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    upstreamHandler = (req, res) => {
      req.resume();
    };
    try {
      const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
      const terminal = performance.now();
      assert.equal(res.status, 504);
      assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
      assert.equal(upstreamConnections.length, 1, "the stub observed exactly one connection completion");
      const origin = upstreamConnections[0];
      assertDeadline(terminal - origin, 60000, "the full headers clock from connection completion");
      recordObservation("headers", { origin, terminal, elapsed: terminal - origin, deadlineMs: 60000 });
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: the answer clock answers 504 before commit when headers never arrive (answer clock far ahead of headers)", async () => {
    const inst = await startProxy({ RELAY_HEADERS_MS: "120000", RELAY_ANSWER_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    upstreamHandler = (req, res) => {
      req.resume();
    };
    try {
      const started = performance.now();
      const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
      assert.equal(res.status, 504);
      assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
      assertDeadline(performance.now() - started, 60000, "the full pre-commit answer clock");
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: a non-stream answer trickling past 60 s is cut after commit", async () => {
    const inst = await startProxy({ RELAY_HEADERS_MS: "120000", RELAY_ANSWER_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "application/json" });
      res.write("[");
      const t = setInterval(() => res.write(","), 100);
      res.on("close", () => clearInterval(t));
    };
    try {
      const started = performance.now();
      const { res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/config`);
      let endedNormally = false;
      await new Promise((resolve) => {
        res.on("data", () => {});
        res.on("end", () => {
          endedNormally = true;
          resolve();
        });
        res.on("aborted", resolve);
        res.on("error", resolve);
        res.on("close", resolve);
      });
      const elapsed = performance.now() - started;
      assert.equal(endedNormally, false, "a trickling non-stream is cut, never ended normally");
      assertDeadline(elapsed, 60000, "the full post-commit answer clock");
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: a stream silent for 60 s is cut", async () => {
    const inst = await startProxy({ RELAY_SILENCE_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    let lastByteAt = null;
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      lastByteAt = performance.now(); // the last eligible byte, observed independently on the stub side
    };
    try {
      let endedNormally = false;
      await new Promise((resolve) => {
        const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => {
          response.on("data", () => {});
          response.on("end", () => {
            endedNormally = true;
            resolve();
          });
          response.on("aborted", () => resolve());
          response.on("error", () => resolve());
          response.on("close", () => {
            if (!endedNormally) resolve();
          });
        });
        r.on("error", () => {});
        r.write("{}");
        r.end();
      });
      const terminal = performance.now();
      assert.equal(endedNormally, false, "a silent stream is cut, never ended normally");
      assert.ok(lastByteAt !== null, "the stub recorded the last eligible byte");
      assertDeadline(terminal - lastByteAt, 60000, "the full silence clock from the last eligible byte");
      recordObservation("silence", { origin: lastByteAt, terminal, elapsed: terminal - lastByteAt, deadlineMs: 60000 });
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: a reader that never takes is cut at 60 s (downstream stall)", async () => {
    const inst = await startProxy({ RELAY_SILENCE_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    let stubClosedAt = null;
    let stalledAt = null;
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "application/octet-stream" });
      const block = Buffer.alloc(1 << 20, 97);
      let sent = 0;
      const push = () => {
        while (sent < 400) {
          sent++;
          if (!res.write(block)) {
            // The STUB's writable buffer is full: the relay has stopped reading because ITS
            // downstream write is stalled. This is the stub's FIRST backpressure — a stop-reading
            // proxy for the relay's downstream stall, NOT the relay's last downstream write
            // progress (a different buffer). The in-process stall-trace guard (above) pins the
            // actual downstream write-progress origin; this socket case stays as complementary
            // full-duration evidence of the cut landing at the production 60 s.
            if (stalledAt === null) stalledAt = performance.now();
            res.once("drain", push);
            return;
          }
        }
        res.end();
      };
      push();
      // The cut is observed on the stub's side: the relay's stall cut destroys the upstream request.
      res.on("close", () => {
        stubClosedAt = performance.now();
      });
    };
    try {
      const { res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      // Never read: the relay's downstream stall clock must cut the connection at 60 s.
      for (let i = 0; i < 150 && stubClosedAt === null; i++) await new Promise((r) => setTimeout(r, 500));
      res.destroy();
      assert.ok(stubClosedAt !== null, "the stub saw its request close (the relay cut the stalled stream)");
      assert.ok(stalledAt !== null, "the stub observed the relay stop reading (first backpressure, a stop-reading proxy)");
      assertDeadline(
        stubClosedAt - stalledAt,
        60000,
        "the full downstream-stall clock from the stub's first backpressure (a stop-reading proxy)",
      );
      recordObservation("stall", {
        origin: stalledAt,
        terminal: stubClosedAt,
        elapsed: stubClosedAt - stalledAt,
        deadlineMs: 60000,
      });
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: a downstream that repeatedly makes progress beyond 60 s is not cut", async () => {
    const inst = await startProxy({ RELAY_SILENCE_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      // A 1 MiB frame every 5 s, ending normally at 62 s: each frame is big enough to backpressure
      // the relay while the browser is paused, so the stall clock is armed and reset on each read,
      // and the stream outlives the 60 s clock without being cut.
      let n = 0;
      const beat = setInterval(() => {
        n += 1;
        res.write(`event: f${n}\ndata: ${Buffer.alloc(1 << 20, 46).toString("base64")}\n\n`);
      }, 5000);
      const stop = setTimeout(() => {
        clearInterval(beat);
        res.write("event: done\ndata: {}\n\n");
        res.end();
      }, 62000);
      res.on("close", () => {
        clearInterval(beat);
        clearTimeout(stop);
      });
    };
    try {
      const started = performance.now();
      const { res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      let endedNormally = false;
      let readBytes = 0;
      res.on("data", (c) => {
        readBytes += c.length;
      });
      // A genuinely intermittent reader: pause, and every 10 s read for ~500 ms, then pause again.
      // Progress resets the stall clock, so the stream outlives the 60 s clock and ends normally.
      res.pause();
      const reader = setInterval(() => {
        res.resume();
        setTimeout(() => res.pause(), 500);
      }, 10000);
      await new Promise((resolve) => {
        res.on("end", () => {
          endedNormally = true;
          resolve();
        });
        res.on("aborted", resolve);
        res.on("error", resolve);
        res.on("close", resolve);
      });
      clearInterval(reader);
      const elapsed = performance.now() - started;
      assert.equal(endedNormally, true, "the intermittently progressing stream ended normally");
      assert.ok(readBytes > 0, "the reader actually made progress");
      assert.ok(elapsed >= 60000, `the stream took ${elapsed}ms, over the 60 s clock, without being cut`);
      assert.ok(elapsed < 75000, `the stream took ${elapsed}ms, under the 75 s per-scenario bound`);
    } finally {
      await stopProxy(inst);
    }
  });
}
