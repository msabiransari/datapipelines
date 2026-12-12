// Worker entry point and shared pure handlers for parallelizing multi-minute sweep matrices in node:test.
// Every handler preserves exact per-fixture / per-field semantics and fresh vm.Context isolation.
import { isMainThread, parentPort, workerData } from "node:worker_threads";
import { engine, engineWith, chartFixtures, inputOf, canonical, typeFixtures, typeInputOf } from "./engine.mjs";
import { violations, WIDTHS, HEIGHTS } from "./geometry.mjs";
import { plant } from "./forms.mjs";

function applyPlants(plants) {
  return (s) => {
    for (const p of plants) plant(s, p.file, p.from, p.to);
  };
}

export function recording(names, edit) {
  const E = engineWith(names, edit);
  const orig = E.axes.labelRow, box = { last: null };
  E.axes.labelRow = function (h, o) {
    const res = orig.apply(this, arguments);
    if (o.whole === true) {
      const s = h.text, gap = h.em("labelGap"), n = o.labels.length, w = o.labels.map((l) => h.width(l.text, s));
      let step = o.plot.w;
      for (let i = 1; i < n; i++) step = Math.min(step, o.labels[i].x - o.labels[i - 1].x);
      if (!(step > 0)) step = 1;
      const widest = Math.max(0, ...w);
      let k = 1;
      while (k * step < widest + gap && k < n) k++;
      const fits = Array.from(o.labels, (label, i) => {
        const room = 2 * Math.min(label.x - o.bounds.x0, o.bounds.x1 - label.x);
        return label.text !== "" && room > 0 && room >= w[i];
      });
      // Each fitting label belongs to one start, given by its index modulo k.
      const starts = Array.from({ length: k }, () => []);
      fits.forEach((fit, i) => { if (fit) starts[i % k].push(i); });
      const bestFirst = starts.reduce((best, row) => row.length > best.length ? row : best);
      const secondChoice = starts[0].length === 0 && bestFirst.length > 0;
      const expected = secondChoice ? bestFirst : starts[0];
      const tied = secondChoice && starts.filter((row) => row.length === bestFirst.length).length > 1;
      box.last = {
        n, k, step, widest, gap, expected, rotated: res.rotated, corner: res.corner, secondChoice, tied, fits,
        drawn: [...res.drawn], texts: [...res.drawn].map((i) => o.labels[i].text),
      };
    }
    return res;
  };
  return { E, box };
}

function textCounts(r) {
  const m = new Map();
  for (const p of r.primitives) if (p.k === "text") m.set(p.text, (m.get(p.text) || 0) + 1);
  return m;
}

export function runChunk(kind, items, payload) {
  if (kind === "fit-r1") {
    const R = engine();
    const fixtures = chartFixtures();
    const { sizeSpecs } = payload;
    const levels = new Set();
    const badByOrder = [];
    let pictures = 0, texts = 0;
    for (const { order, sizeIdx, fixtureIdx } of items) {
      const { tokens, ws, hs } = sizeSpecs[sizeIdx];
      const f = fixtures[fixtureIdx];
      const bad = [];
      for (const w of ws) {
        for (const h of hs) {
          const r = R.render(inputOf(f.fixture, w, h, { theme: { base: "light", tokens } }));
          const v = violations(r.primitives, w, h);
          pictures++;
          texts += v.texts;
          levels.add(r.level);
          for (const x of v.violations) bad.push(`${JSON.stringify(tokens)} ${f.name} ${w}x${h} ${r.level} ${x.inv}: ${x.what}`);
        }
      }
      if (bad.length > 0) badByOrder.push({ order, bad });
    }
    return { pictures, texts, levels: [...levels], badByOrder };
  }

  if (kind === "look-a14-base") {
    const R = engine();
    const fixtures = chartFixtures();
    const { frames } = payload;
    const rendered = [];
    for (const { fixtureIdx } of items) {
      const f = fixtures[fixtureIdx];
      const frameBuffers = frames.map(([w, h]) => Buffer.from(canonical(R.render(inputOf(f.fixture, w, h))), "utf8"));
      rendered.push({ fixtureIdx, frameBuffers });
    }
    return { rendered };
  }

  if (kind === "look-a14") {
    const R = engine();
    const fixtures = chartFixtures();
    const { frames, otherMap, baseSab = null, baseOffsets = null } = payload;
    const otherValue = (name, v) => {
      if (Object.prototype.hasOwnProperty.call(otherMap, name)) return otherMap[name];
      if (typeof v === "boolean") return !v;
      if (typeof v === "number") return v <= 1 ? v * 0.8 : v * 1.25;
      if (Array.isArray(v)) return v.map((x) => x * 1.25);
      throw new Error("A14 has no other value for " + name);
    };
    const baseView = baseSab ? new Uint8Array(baseSab) : null;
    const lazyBase = baseView ? null : new Map();
    const frameCount = frames.length;
    const differsFromBase = (fixtureIdx, frameIdx, f, w, h, candidateCanonical) => {
      if (baseView) {
        const slot = (fixtureIdx * frameCount + frameIdx) * 2;
        const start = baseOffsets[slot];
        const end = baseOffsets[slot + 1];
        const candBuf = Buffer.from(candidateCanonical, "utf8");
        if (candBuf.length !== end - start) return true;
        return Buffer.compare(candBuf, baseView.subarray(start, end)) !== 0;
      }
      const k = fixtureIdx * frameCount + frameIdx;
      let expected = lazyBase.get(k);
      if (expected === undefined) {
        expected = canonical(R.render(inputOf(f.fixture, w, h)));
        lazyBase.set(k, expected);
      }
      return candidateCanonical !== expected;
    };
    const dead = [];
    for (const { order, name } of items) {
      const E = engine();
      E.tables.LOOK[name].value = otherValue(name, E.tables.LOOK[name].value);
      let changed = false;
      for (let fi = 0; fi < fixtures.length; fi++) {
        const f = fixtures[fi];
        for (let fr = 0; fr < frameCount; fr++) {
          const [w, h] = frames[fr];
          if (differsFromBase(fi, fr, f, w, h, canonical(E.render(inputOf(f.fixture, w, h))))) {
            changed = true;
            break;
          }
        }
        if (changed) break;
      }
      if (!changed) dead.push({ order, name });
    }
    return { dead };
  }

  if (kind === "look-la3-end") {
    const R = engine();
    const fixtures = chartFixtures();
    const { tokens } = payload;
    const heights = [...HEIGHTS, 900];
    const levels = new Set();
    const badByOrder = [];
    let pictures = 0, texts = 0;
    for (const { order, fixtureIdx } of items) {
      const f = fixtures[fixtureIdx];
      const bad = [];
      for (const w of WIDTHS) {
        for (const h of heights) {
          const r = R.render(inputOf(f.fixture, w, h, { theme: { base: "light", tokens } }));
          const v = violations(r.primitives, w, h);
          pictures++;
          texts += v.texts;
          levels.add(r.level);
          for (const x of v.violations) if (x.inv !== "I4") bad.push(`${x.inv} ${f.name} ${w}x${h}: ${x.what}`);
        }
      }
      if (bad.length > 0) badByOrder.push({ order, bad });
    }
    return { pictures, texts, levels: [...levels], badByOrder };
  }

  if (kind === "look-la3-between") {
    const R = engine();
    const fixtures = chartFixtures();
    const { corners } = payload;
    const badByOrder = [];
    let pictures = 0;
    for (const { order, cornerIdx, fixtureIdx } of items) {
      const tokens = corners[cornerIdx];
      const f = fixtures[fixtureIdx];
      const bad = [];
      for (let w = 240; w <= 1600; w += 120) {
        for (const h of [100, 200, 300, 480, 700]) {
          const v = violations(R.render(inputOf(f.fixture, w, h, { theme: { base: "light", tokens } })).primitives, w, h);
          pictures++;
          for (const x of v.violations) if (x.inv !== "I4") bad.push(`${JSON.stringify(tokens)} ${x.inv} ${f.name} ${w}x${h}: ${x.what}`);
        }
      }
      if (bad.length > 0) badByOrder.push({ order, bad });
    }
    return { pictures, badByOrder };
  }

  if (kind === "label-row-a3-product") {
    const { frames, plants } = payload;
    const Now = engine(), Base = engine(applyPlants(plants));
    const fixtures = chartFixtures();
    let compared = 0;
    const diffByOrder = [];
    for (const { order, fixtureIdx } of items) {
      const f = fixtures[fixtureIdx];
      const diffs = [];
      for (const [w, h] of frames) {
        compared++;
        if (canonical(Now.render(inputOf(f.fixture, w, h))) !== canonical(Base.render(inputOf(f.fixture, w, h)))) {
          diffs.push(`${f.wire}/${f.name} ${w}x${h}`);
        }
      }
      if (diffs.length > 0) diffByOrder.push({ order, diffs });
    }
    return { compared, diffByOrder };
  }

  if (kind === "label-row-a3-types") {
    const { names, frames, plants } = payload;
    const now = recording(names, null), base = recording(names, applyPlants(plants));
    const byType = new Map(names.map((n) => [n, typeFixtures(n)]));
    let typeCompared = 0;
    const results = [];
    for (const { order, typeName, fixtureIdx } of items) {
      const f = byType.get(typeName)[fixtureIdx];
      const id = `${typeName}/${f.name}`;
      const changedFrames = [];
      const bad = [];
      for (const [w, h] of frames) {
        typeCompared++;
        now.box.last = base.box.last = null;
        const a = base.E.render(typeInputOf(f.fixture, w, h)), b = now.E.render(typeInputOf(f.fixture, w, h));
        if (canonical(a) === canonical(b)) continue;
        changedFrames.push(`${w}x${h}`);
        const A = base.box.last, B = now.box.last;
        if (!A || A.drawn.length !== 0) bad.push(`${id} ${w}x${h}: the base's label row was not empty: ${JSON.stringify(A && A.texts)}`);
        if (!B || B.drawn.length === 0) bad.push(`${id} ${w}x${h}: no label drawn after`);
        const ta = textCounts(a), tb = textCounts(b);
        for (const [text, c] of ta) if ((tb.get(text) || 0) < c) bad.push(`${id} ${w}x${h}: loses the text ${JSON.stringify(text)}`);
        for (const [text, c] of tb) if (c > (ta.get(text) || 0) && !(B && B.texts.includes(text))) bad.push(`${id} ${w}x${h}: gains the text ${JSON.stringify(text)}, not a label of the row`);
      }
      if (changedFrames.length > 0 || bad.length > 0) results.push({ order, id, changedFrames, bad });
    }
    return { typeCompared, results };
  }

  throw new Error("unknown sweep worker kind: " + kind);
}

if (!isMainThread && parentPort) {
  const { kind, items, payload } = workerData;
  parentPort.postMessage(runChunk(kind, items, payload));
}
