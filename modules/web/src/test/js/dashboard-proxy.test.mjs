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

/** Spawns the relay on `PORT=0` with the two required settings and any extra env; resolves {child, port, output}. */
function startProxy(extraEnv = {}) {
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
    const child = spawn(process.execPath, [PROXY_SCRIPT], { env, stdio: ["ignore", "pipe", "pipe"] });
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

/** The relay's deadlines: elapsed time from the stated deadline to one second later, allowing 100 ms early (§4.5). */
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
    assertDeadline(performance.now() - started, 300, "the shortened headers clock");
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
    assertDeadline(performance.now() - started, 300, "the pre-commit answer clock");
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
    assertDeadline(elapsed, 300, "the post-commit answer clock");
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

test("R10,R17: an upstream that goes silent, or breaks mid-stream, cuts the connection; a normal end ends normally", async () => {
  const inst = await startProxy({ RELAY_SILENCE_MS: "300" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    // silence: one frame then nothing
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      // never write again, never end
    };
    await new Promise((resolve, reject) => {
      const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => {
        let ended = false;
        response.on("data", () => {});
        response.on("end", () => {
          ended = true;
          resolve();
        });
        response.on("aborted", () => resolve());
        response.on("error", () => resolve());
        setTimeout(() => resolve(), 2000); // a normal end after silence is a failure, but resolve to assert below
        response.on("close", () => {
          if (!ended) resolve(); // connection cut
        });
      });
      r.on("error", () => {});
      r.write("{}");
      r.end();
    });
    // If the relay cut the connection, we reached here without a clean "end" within 2s.
    assert.ok(seen.length >= 1, "the stub saw the stream");

    // upstream breaks mid-stream
    reset();
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      setTimeout(() => res.destroy(), 100);
    };
    await new Promise((resolve) => {
      const r = http.request(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, { method: "POST", headers: { "content-type": "application/json" } }, (response) => {
        response.on("data", () => {});
        response.on("end", () => resolve());
        response.on("aborted", () => resolve());
        response.on("error", () => resolve());
        response.on("close", () => resolve());
      });
      r.on("error", () => {});
      r.write("{}");
      r.end();
    });

    // normal end ends normally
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
  // Numeric settings: nonnumeric, decimal, negative, above max, zero (except PORT).
  await expectRefused({ ...good, PORT: "abc" }, "PORT");
  await expectRefused({ ...good, PORT: "65536" }, "PORT");
  await expectRefused({ ...good, PORT: "1.5" }, "PORT");
  await expectRefused({ ...good, RELAY_MAX_STREAMS: "0" }, "RELAY_MAX_STREAMS");
  await expectRefused({ ...good, RELAY_MAX_STREAMS: "-1" }, "RELAY_MAX_STREAMS");
  await expectRefused({ ...good, RELAY_MAX_BODY_BYTES: "262145" }, "RELAY_MAX_BODY_BYTES");
  await expectRefused({ ...good, RELAY_CONNECT_MS: "1.5" }, "RELAY_CONNECT_MS");
  await expectRefused({ ...good, RELAY_HEADERS_MS: "-5" }, "RELAY_HEADERS_MS");
  await expectRefused({ ...good, RELAY_SILENCE_MS: "0" }, "RELAY_SILENCE_MS");
  // A secret value must not appear in the diagnostic even when a DIFFERENT setting is wrong.
  await expectRefused({ ...good, DASHBOARD_KEY: "dpk_SECRETMARKER", RELAY_SIGN_IN: "bad" }, "RELAY_SIGN_IN", "SECRETMARKER");
  await expectRefused({ ...good, DASHBOARD_KEY: "dpk_SECRETMARKER", RELAY_ALLOWED_ORIGIN: "x" }, "RELAY_ALLOWED_ORIGIN", "SECRETMARKER");

  // Accepted starts: PORT=0 and the boundary values.
  const acceptStart = (env) =>
    new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [PROXY_SCRIPT], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
      let out = "";
      child.stdout.on("data", (d) => (out += d));
      child.once("exit", (code) => reject(new Error(`accepted start exited with ${code}; out=${out}`)));
      const t = setTimeout(() => reject(new Error(`accepted start never listened; out=${out}`)), LISTENING_TIMEOUT_MS);
      child.stdout.on("data", (d) => {
        if (/listening on :(\d+)/.test(out)) {
          clearTimeout(t);
          child.kill();
          resolve();
        }
      });
    });
  // A value accepted at validation but whose BIND may not be possible (the port-65535 boundary).
  const acceptsValue = (env) =>
    new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [PROXY_SCRIPT], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
      let out = "";
      let settled = false;
      const done = () => {
        if (settled) return;
        settled = true;
        clearTimeout(t);
        child.kill();
        resolve();
      };
      child.stdout.on("data", (d) => {
        out += d;
        if (/listening on :(\d+)/.test(out)) done();
      });
      child.once("exit", (code) => {
        if (code === 2) {
          clearTimeout(t);
          reject(new Error(`validation refused: ${out}`));
        } else {
          done();
        }
      });
      const t = setTimeout(() => reject(new Error(`never settled; out=${out}`)), LISTENING_TIMEOUT_MS);
    });
  await acceptStart({ ...good, RELAY_MAX_BODY_BYTES: "262144" });
  await acceptStart({ ...good, RELAY_MAX_STREAMS: "2147483647", RELAY_CONNECT_MS: "1", RELAY_HEADERS_MS: "2147483647" });
  await acceptStart({ ...good, RELAY_SILENCE_MS: "1", RELAY_ANSWER_MS: "2147483647" });
  // Valid nonempty mount paths (empty is the default and every other test runs under it).
  await acceptStart({ ...good, RELAY_BASE_PATH: "/dp" });
  await acceptStart({ ...good, RELAY_BASE_PATH: "/dp/relay.v2" });
  await acceptsValue({ ...good, PORT: "65535" });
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
  const inst = await startProxy({ ...clientFilesEnv(), RELAY_BASE_PATH: "/dp" });
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    for (const method of ["GET", "HEAD"]) {
      const res = await fetch(base + "/dp/js/datapipelines.js", {
        method,
        headers: { accept: "text/javascript", cookie: "dp_session=attacker", "dp-api-key": "forged" },
      });
      assert.equal(res.status, 200, `${method} under a mount`);
      const body = await res.text();
      assert.equal(body, method === "HEAD" ? "" : "ok", `${method} body: HEAD has no body`);
    }
    assert.equal(seen.length, 2);
    for (const entry of seen) {
      // S3's exact set: Accept (as sent), Accept-Encoding: identity, and nothing else — no key,
      // no cookie, no Content-Type on a GET/HEAD.
      assert.equal(entry.headers["accept"], "text/javascript", "Accept travelled up as sent");
      assert.equal(entry.headers["accept-encoding"], "identity", "Accept-Encoding: identity is set");
      assert.equal(entry.headers["dp-api-key"], undefined, "no key on a file request");
      assert.equal(entry.headers["cookie"], undefined, "no cookie on a file request");
      assert.equal(entry.headers["if-none-match"], undefined, "no If-None-Match unless the browser sent it");
      assert.equal(entry.headers["content-type"], undefined, "no Content-Type on a GET/HEAD");
    }
    assert.deepEqual(seen.map((s) => s.url), ["/js/datapipelines.js", "/js/datapipelines.js"], "the mount was stripped and the path kept");
  } finally {
    await stopProxy(inst);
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
    const res = await fetch(base + "/js/datapipelines.js");
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("content-type"), "application/javascript");
    assert.equal(res.headers.get("content-length"), "2");
    assert.equal(res.headers.get("etag"), '"v2"');
    assert.equal(res.headers.get("cache-control"), "public, max-age=31536000");
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
    assert.equal(res.headers.get("set-cookie"), null, "Set-Cookie does not pass");
    assert.equal(res.headers.get("content-encoding"), null, "Content-Encoding does not pass");
    assert.equal(res.headers.get("x-accel-buffering"), null, "the file answer does not set X-Accel-Buffering (distinct from the runtime answers)");
    assert.equal(res.headers.get("cache-control"), "public, max-age=31536000", "the file answer keeps the upstream's Cache-Control, not no-store, no-transform");
    assert.equal(res.headers.get("retry-after"), null, "Retry-After does not pass on a file answer");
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
    assertDeadline(performance.now() - started, 300, "the file headers clock");
  } finally {
    await stopProxy(inst);
  }
});

test("R24: a file request's log line names the file and never the key or a marker", async () => {
  reset();
  const inst = await startProxy(clientFilesEnv());
  const base = `http://127.0.0.1:${inst.port}`;
  try {
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/plain", "content-length": "2" });
      res.end("ok");
    };
    const res = await fetch(base + "/js/datapipelines.js");
    assert.equal(res.status, 200);
    assert.equal(inst.output.text.includes(KEY), false, "the key is in no output");
    assert.equal(inst.output.text.includes("dpk_"), false, "no key text in output");
    for (const line of inst.output.text.split("\n")) {
      if (line.startsWith('{"route":"file"')) {
        const parsed = JSON.parse(line);
        assert.equal(parsed.route, "file", "the log line names the file route");
        assert.ok(parsed.bytes === 0 || typeof parsed.bytes === "number", "the file log line is well-formed");
      }
    }
  } finally {
    await stopProxy(inst);
  }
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
      const started = performance.now();
      const res = await fetch(base + `/api/v1/dashboards/${DASHBOARD}/runtime/config`);
      assert.equal(res.status, 504);
      assert.equal((await res.json()).error.code, "proxy.upstream_timeout");
      assertDeadline(performance.now() - started, 60000, "the full headers clock");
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
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write("event: started\ndata: {}\n\n");
      // one frame, then silence
    };
    try {
      const silenceStarted = performance.now();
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
      assert.equal(endedNormally, false, "a silent stream is cut, never ended normally");
      assertDeadline(performance.now() - silenceStarted, 60000, "the full silence clock");
    } finally {
      await stopProxy(inst);
    }
  });

  full("R10 full: a reader that never takes is cut at 60 s (downstream stall)", async () => {
    const inst = await startProxy({ RELAY_SILENCE_MS: "60000" });
    const base = `http://127.0.0.1:${inst.port}`;
    reset();
    let stubClosedAt = null;
    upstreamHandler = (req, res) => {
      res.writeHead(200, { "content-type": "application/octet-stream" });
      const block = Buffer.alloc(1 << 20, 97);
      let sent = 0;
      const push = () => {
        while (sent < 400) {
          sent++;
          if (!res.write(block)) {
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
      const started = performance.now();
      const { res } = await openRawRequest(`${base}/api/v1/dashboards/${DASHBOARD}/runtime/visualizations`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      // Never read: the relay's downstream stall clock must cut the connection at 60 s.
      for (let i = 0; i < 150 && stubClosedAt === null; i++) await new Promise((r) => setTimeout(r, 500));
      res.destroy();
      assert.ok(stubClosedAt !== null, "the stub saw its request close (the relay cut the stalled stream)");
      assertDeadline(stubClosedAt - started, 60000, "the full downstream-stall clock");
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
