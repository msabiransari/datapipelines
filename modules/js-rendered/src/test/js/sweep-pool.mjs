// Bounded worker_threads fan-out for multi-minute deterministic sweep matrices.
import { availableParallelism } from "node:os";
import { Worker } from "node:worker_threads";
import { runChunk } from "./sweep-worker.mjs";

const WORKER_URL = new URL("./sweep-worker.mjs", import.meta.url);

export function sweepWorkerCount(itemCount) {
  if (itemCount <= 1) return 1;
  const raw = process.env.DP_JS_RENDERED_SWEEP_WORKERS;
  const requested = raw !== undefined && raw.trim() !== "" ? Number(raw) : Math.min(8, Math.max(1, availableParallelism()));
  if (!Number.isInteger(requested) || requested < 1) {
    throw new Error(`DP_JS_RENDERED_SWEEP_WORKERS must be a positive integer, got: ${JSON.stringify(raw)}`);
  }
  return Math.min(requested, 32, itemCount);
}

export async function runSweep(kind, items, payload) {
  const count = sweepWorkerCount(items.length);
  if (count <= 1) return [runChunk(kind, items, payload)];

  // Strided partitioning balances heavy fixtures / late-alphabetical chart families evenly across workers.
  const buckets = Array.from({ length: count }, () => []);
  for (let i = 0; i < items.length; i++) buckets[i % count].push(items[i]);

  const workers = [];
  let abortPromise = null;
  const abortAll = () => {
    if (abortPromise === null) {
      abortPromise = Promise.allSettled(workers.map((w) => w.terminate()));
    }
    return abortPromise;
  };

  const promises = [];
  try {
    for (const bucket of buckets) {
      const worker = new Worker(WORKER_URL, { workerData: { kind, items: bucket, payload } });
      workers.push(worker);
      const promise = new Promise((resolve, reject) => {
        let settled = false;
        let hasResult = false;
        let result;
        const fail = (err) => {
          if (settled) return;
          settled = true;
          abortAll().finally(() => reject(err));
        };
        worker.on("message", (msg) => {
          if (hasResult) {
            fail(new Error(`sweep worker (${kind}) posted more than one result message`));
            return;
          }
          hasResult = true;
          result = msg;
        });
        worker.on("error", (err) => fail(err));
        worker.on("exit", (code) => {
          if (settled) return;
          if (code !== 0) {
            fail(new Error(`sweep worker (${kind}) exited with non-zero code ${code}`));
            return;
          }
          if (!hasResult) {
            fail(new Error(`sweep worker (${kind}) exited cleanly without posting a result`));
            return;
          }
          settled = true;
          resolve(result);
        });
      });
      // Prevent unhandled rejection if a subsequent Worker constructor throws before Promise.all attaches.
      promise.catch(() => {});
      promises.push(promise);
    }
  } catch (err) {
    await abortAll();
    await Promise.allSettled(promises);
    throw err;
  }

  return Promise.all(promises);
}
