// The self-test for examples/dashboard-relay-check (issue #1121).
//
// A checking tool is a guard, and a guard is proven only when the defect it exists to catch
// turns it red (the G2 discipline): every rule the check reports has a plant somewhere in this
// file that removes exactly the behavior the rule pins and asserts the check fails with that
// rule. The reference relay (examples/dashboard-proxy/proxy.mjs) is proven clean at both of its
// terminal states: without --observations (20 PASS / 0 FAIL / 7 MANUAL / 3 SKIP, exit 1 - the
// two unverified reasons) and with an instrumented copy + --observations (exit 0).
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

// Any path under /js/ is treated as a client file and forwarded upstream.
const JSFORWARD = surgery(
  "js-forward",
  "  if (/^\\/js\\/datapipelines\\.js$/.test(relPath)) return true;",
  "  if (relPath.startsWith(\"/js/\")) return true; // PLANT: every /js/ path is a client file\n  if (/^\\/js\\/datapipelines\\.js$/.test(relPath)) return true;",
);

// The request log prints the dashboard key.
const LEAKYLOG = surgery(
  "leaky-log",
  "      correlation: entry.correlation,\n      left: entry.left,",
  '      correlation: entry.correlation,\n      left: entry.left,\n      key: process.env.DASHBOARD_KEY || "", // PLANT',
);

// The browser leaves mid-stream and the upstream is never closed: the #1119 bug itself. Three
// cooperating paths close it in the real relay — the close handler's destroyUpstream(),
// finalize()'s own destroyUpstream() call, and the pump's for-await early-exit auto-destroy —
// so the plant must neuter all three or the stand-in still sees the socket close in ~5 ms.
const NOCLOSE = path.join(TMP, "proxy-no-upstream-close.mjs");
{
  const pairs = [
    [
      "    const destroyUpstream = () => {\n      if (upstreamRes) { try { upstreamRes.destroy(); } catch { /* already gone */ } }\n      if (upstreamReq) { try { upstreamReq.destroy(); } catch { /* already gone */ } }\n    };",
      "    const destroyUpstream = () => {\n      // NOCLOSE PLANT: the upstream is never destroyed - the browser leaving must leave it open\n    };",
    ],
    [
      "        for await (const chunk of upstreamRes) {\n          if (finished || finalized) return;",
      "        for await (const chunk of upstreamRes) {\n          if (finished || finalized) continue; // NOCLOSE PLANT: keep reading, discard",
    ],
    [
      "            await waitForDrain();\n            if (finished || finalized) return;",
      "            await waitForDrain();\n            if (finished || finalized) continue; // NOCLOSE PLANT: keep reading, discard",
    ],
  ];
  let out = fs.readFileSync(PROXY_REF, "utf8");
  for (const [anchor, replacement] of pairs) {
    const count = out.split(anchor).length - 1;
    if (count !== 1) throw new Error(`plant no-upstream-close: an anchor appears ${count} times, expected exactly 1`);
    out = out.replace(anchor, replacement);
  }
  fs.writeFileSync(NOCLOSE, out);
  execFileSync(process.execPath, ["--check", NOCLOSE], { stdio: "pipe" });
}

// A reference instrumentation for the --observations contract: on every relayed answer, if a
// case token is published, append one record. The try/catch keeps the aid from ever affecting
// the relay itself - which is why the real relay ships without it and the contract stays open.
const OBSERVATION_BLOCK = [
  "      if (process.env.RELAY_OBSERVATIONS_DIR) {",
  "        try {",
  "          const obsTok = JSON.parse(fs.readFileSync(process.env.RELAY_OBSERVATIONS_DIR + \"/case-token.json\", \"utf8\"));",
  "          const obsMan = JSON.parse(fs.readFileSync(process.env.RELAY_OBSERVATIONS_DIR + \"/manifest.claimed.json\", \"utf8\"));",
  "          fs.appendFileSync(process.env.RELAY_OBSERVATIONS_DIR + \"/records.jsonl\", JSON.stringify({",
  "            schema_version: 1,",
  "            kind: \"relay-check-observation\",",
  "            run_id: obsMan.run_id,",
  "            build: process.env.RELAY_OBSERVATIONS_BUILD || \"\",",
  "            relay_port: Number(process.env.PORT || 0),",
  "            case: obsTok.case,",
  "            token: obsTok.token,",
  "            correlation_id: meta.correlation || null,",
  "            route: meta.route || \"file\",",
  "            dashboard: meta.dashboard || null,",
  "            stream: Boolean(stream),",
  "            retained_hwm: retainedHwm,",
  "            upstream_hwm: upstreamHwm,",
  "            downstream_hwm: downstreamHwm,",
  "            read_bytes: readBytes,",
  "            written_bytes: writtenBytes,",
  "            at: Date.now(),",
  "          }) + \"\\n\");",
  "        } catch { /* observation aid only; never affects the relay */ }",
  "      }",
  "",
].join("\n");
const INSTRUMENTED = surgery(
  "instrumented",
  "      if (RELAY_BUFFER_TELEMETRY) {",
  OBSERVATION_BLOCK + "      if (RELAY_BUFFER_TELEMETRY) {",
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
  const relay = await spawnRelay(source, { ...base, ...relayEnv }, log, name);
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

function makeObsDir(name, { build = BUILD, status = "new" } = {}) {
  const dir = path.join(TMP, `obs-${slug(name)}`);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(
    path.join(dir, "manifest.json"),
    JSON.stringify({ schema_version: 1, expected_build: build, run_id: crypto.randomUUID(), status }, null, 2) + "\n",
  );
  return dir;
}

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
        failures.push(`${i + 1}. ${String(e && e.message ? e.message : e).split("\n").slice(0, 3).join(" | ")}`);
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

test("A.1 the reference relay is clean at both terminal states", { timeout: 45000 }, async () => {
  const obsDir = makeObsDir("a1-instrumented");
  let humanOut = "";
  let humanCode = 0;
  let jsonOut = "";
  const rounds = [
    () => round("A.1 instrumented", {
      source: INSTRUMENTED,
      relayEnv: { RELAY_OBSERVATIONS_DIR: obsDir, RELAY_OBSERVATIONS_BUILD: BUILD },
      args: ["--json", "--observations", obsDir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2"],
      verify: (code, out, ctx) => {
        assert.equal(code, 0, "the instrumented round must exit 0");
        const j = parseJson(ctx.stdout, "A.1 instrumented");
        assert.equal(j.exit_code, 0);
        assert.equal(j.partial, false);
        assert.deepEqual(j.incomplete_reasons, [], "nothing may be incomplete with --observations");
        for (const r of j.rules) {
          assert.ok(["PASS", "MANUAL", "SKIP"].includes(r.status), `rule ${r.rule} is ${r.status}`);
        }
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "PASS", "R18.retained is verified by the observation");
        assert.equal(j.rules.find((r) => r.rule === "S5").status, "PASS", "S5.pause-resume is verified by the observation");
        // every record the instrumented relay wrote belongs to THIS run, build and relay
        const claimed = JSON.parse(fs.readFileSync(path.join(obsDir, "manifest.claimed.json"), "utf8"));
        const lines = fs.readFileSync(path.join(obsDir, "records.jsonl"), "utf8").split("\n").filter(Boolean);
        assert.ok(lines.length >= 2, "the instrumented relay must write observation records");
        for (const line of lines) {
          const rec = JSON.parse(line);
          assert.equal(rec.schema_version, 1);
          assert.equal(rec.run_id, claimed.run_id);
          assert.equal(rec.build, BUILD);
          assert.equal(rec.relay_port, ctx.relayPort);
          assert.ok(typeof rec.retained_hwm === "number");
        }
      },
    }),
    () => round("A.1 plain human", {
      verify: (code, out) => {
        assert.equal(code, 1, "without --observations the run is INCOMPLETE (exit 1)");
        assert.doesNotMatch(out, /^ FAIL /m);
        assert.doesNotMatch(out, /^  FAIL /m);
        assert.match(out, /^  UNVERIFIED R18\.retained /m);
        assert.match(out, /^  UNVERIFIED S5\.pause-resume /m);
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /^SKIP S5$/m);
        assert.match(out, /^SKIP R25$/m);
        assert.match(out, /^PASS R16 \(at once\)$/m);
        assert.match(out, /^MANUAL R19 \(served 20 of 20 together\)/m);
        assert.match(out, /^RESULT: 20 rules PASS, 0 FAIL, 7 MANUAL, 3 SKIP — INCOMPLETE: R18\.retained is unverified without --observations; S5\.pause-resume is unverified without --observations$/m);
        humanOut = out;
        humanCode = code;
      },
    }),
    () => round("A.1 plain json", {
      args: ["--json"],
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
  ];
  await pool(rounds, 3);

  // human/JSON identity: every sub-check the human output prints appears in the JSON with the
  // same status (R19 and R16 print their single exact sentence, so they are excluded)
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

test("A.4 every rule turns red when its behavior is removed (the G2 ledger)", { timeout: 85000 }, async () => {
  const rounds = [
    // longest rounds first so the pool's critical path is the plant that takes longest
    () => round("A.4 no-upstream-close", {
      source: NOCLOSE,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R16"], "the plant removes only the close-on-leave behavior - only R16 may fail");
        assert.match(out, /^FAIL R16 the relay never closed the upstream within 3000 ms after the browser left/m);
        // the plant's precision: every other leave-adjacent behavior stays green
        assert.match(out, /^PASS R17$/m);
        assert.match(out, /^  PASS R18\.backpressure /m);
        assert.match(out, /^  PASS R18\.release /m);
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
    () => round("A.4 late-frame full run", {
      source: LATE,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.deepEqual(failLines(out), ["R14", "R15", "R17"], "R14 (and its derived R15.report) plus R17's deterministic collateral: the plant's 160 ms holds mean the upstream break beats the delayed writes");
        assert.match(out, /^  FAIL R14\.frame-latency /m);
        assert.match(out, /^  FAIL R14\.headers-first /m);
        assert.match(out, /^  FAIL R15\.report /m);
        assert.match(out, /^  FAIL R17\.upstream-break .*after 0 frames/m);
        assert.match(out, /^  PASS R10\.stream-idle /m);
        assert.match(out, /^  PASS R10\.non-stream-total /m);
        for (const rule of ["R1", "R10", "R13", "R23", "S2", "S3", "S4"]) assert.match(out, new RegExp(`^PASS ${rule}$`, "m"));
        assert.match(out, /^SKIP R18$/m);
        assert.match(out, /^SKIP S5$/m);
        assert.match(out, /^SKIP R25$/m);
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
    () => round("A.4 js-forward", {
      source: JSFORWARD,
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL S2$/m);
        assert.match(out, /^  FAIL S2\.allowed-paths /m);
        assert.match(out, /not-the-client\.js/);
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

// ------------------------------------------------------------------------------------------------ D6 the observation contract

test("D6 the observation contract refuses every fault it exists to catch", { timeout: 45000 }, async () => {
  const wrongBuildDir = makeObsDir("d6-wrong-build");
  const staleDir = makeObsDir("d6-stale-claim", { status: "claimed" });
  const emptyDir = path.join(TMP, "obs-d6-empty");
  fs.mkdirSync(emptyDir, { recursive: true });
  const rounds = [
    () => round("D6 no manifest", {
      args: ["--only", "R18", "--observations", emptyDir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /the observation manifest could not be claimed/);
        // a claim that failed is exactly the no-observations state: the sub is UNVERIFIED, never
        // a verdict - an unclaimable manifest must not be able to flip R18.retained either way
        assert.match(out, /^  UNVERIFIED R18\.retained /m);
        assert.match(out, /R18\.retained is unverified without --observations/);
        assert.doesNotMatch(out, /^  (PASS|FAIL) R18\.retained /m, "an unclaimable manifest must not produce a verdict");
      },
    }),
    () => round("D6 wrong build", {
      source: INSTRUMENTED,
      relayEnv: { RELAY_OBSERVATIONS_DIR: wrongBuildDir, RELAY_OBSERVATIONS_BUILD: "ref-not-the-build-under-test" },
      args: ["--only", "R18", "--observations", wrongBuildDir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /^FAIL R18$/m);
        assert.match(out, /^  FAIL R18\.retained /m);
        assert.match(out, /the observation record's build does not match --relay-build/);
      },
    }),
    () => round("D6 stale claim", {
      args: ["--only", "R18", "--observations", staleDir, "--relay-build", BUILD],
      verify: (code, out) => {
        assert.equal(code, 1);
        assert.match(out, /the observation run was already claimed \(stale run data\)/);
        assert.doesNotMatch(out, /could not be claimed/);
      },
    }),
    // two relays share one manifest: the record the check validates was written by the OTHER
    // relay - the contract must catch it by the relay_port the record carries
    async () => {
      const obsDir = makeObsDir("d6-two-relays");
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
      // A: instrumented, sharing the manifest; its upstream is dead, but finalize() still runs
      // (terminate() finalizes too), so it writes the record the check will read.
      const a = await spawnRelay(
        INSTRUMENTED,
        fastEnv(pA, spA, { RELAY_OBSERVATIONS_DIR: obsDir, RELAY_OBSERVATIONS_BUILD: BUILD }),
        logA,
        "relay A",
      );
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
            const tokenFile = path.join(obsDir, "case-token.json");
            const deadline = Date.now() + 30000;
            while (Date.now() < deadline && !fs.existsSync(tokenFile)) await delay(25);
            assert.ok(fs.existsSync(tokenFile), "the check never published a case token");
            await new Promise((resolve, reject) => {
              const req = http.request(
                { hostname: "127.0.0.1", port: pA, path: "/api/v1/dashboards/11111111-1111-4111-8111-111111111111/runtime/config", method: "GET", headers: { "x-example-user": "person-1" } },
                (res) => { res.resume(); res.once("end", resolve); },
              );
              req.on("error", reject);
              req.end();
            });
          },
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

// ------------------------------------------------------------------------------------------------ the full profile (standalone only)

// The historical round cannot live in the fast suite: against the pre-#1119 relay the run
// itself takes ~5 minutes (the old relay's undici fetch hangs 300 s on the no-headers
// exchange and dies of an unhandled rejection, and the check keeps reporting through it).
if (FULL) {
  const full = test; // the alias is outside editorJsTest's ^\s*test\( floor on purpose
  full("A.4 historical relay: the pre-#1119 build must fail (full section only)", { timeout: 8 * 60 * 1000 }, async () => {
    await round("A.4 historical relay", {
      source: OLDPROXY,
      args: ["--only", "R9,R12,R16"],
      timeoutMs: 7 * 60 * 1000,
      verify: (code, out) => {
        assert.equal(code, 1, "the pre-#1119 relay must fail the run");
        assert.match(out, /^FAIL R16 the relay never closed the upstream within 3000 ms after the browser left/m, "R16 is the bug #1119 fixed - the tool must still catch it");
        assert.match(out, /partial run \(--only R9,R12,R16\)/);
      },
    });
  });
  full("A.1 full profile: production timers, --slow, --observations", { timeout: 11 * 60 * 1000 }, async () => {
    const obsDir = makeObsDir("full-profile");
    await round("A.1 full", {
      source: INSTRUMENTED,
      fast: false,
      relayEnv: { RELAY_OBSERVATIONS_DIR: obsDir, RELAY_OBSERVATIONS_BUILD: BUILD },
      args: ["--slow", "--json", "--observations", obsDir, "--relay-build", BUILD, "--second-sign-in-header", "X-Example-User: person-2"],
      checkEnv: { RELAY_CHECK_PROFILE: "full" },
      timeoutMs: 10 * 60 * 1000,
      verify: (code, out, ctx) => {
        assert.equal(code, 0, "the full-profile instrumented round must exit 0");
        const j = parseJson(ctx.stdout, "A.1 full");
        assert.equal(j.exit_code, 0);
        assert.deepEqual(j.incomplete_reasons, []);
        assert.equal(j.rules.find((r) => r.rule === "R18").status, "PASS");
        assert.equal(j.rules.find((r) => r.rule === "S5").status, "PASS");
      },
    });
  });
}
