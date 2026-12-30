import { execFile } from "node:child_process";
import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";
import { PiRunner, type RunnerOptions } from "./runner.js";
import { tokensMatch, validateRunRequest } from "./security.js";
import { RunStore } from "./store.js";

const execFileAsync = promisify(execFile);

export const DEFAULT_PORT = 8791;
export const DEFAULT_MAX_CONCURRENT = 1;
const MAX_BODY_BYTES = 2 * 1024 * 1024;

export interface RunnerServerOptions extends RunnerOptions {
  /** PI_RUNNER_TOKEN override (defaults to process.env.PI_RUNNER_TOKEN). */
  token?: string;
  /** MAX_CONCURRENT override (defaults to process.env.MAX_CONCURRENT or 1). */
  maxConcurrent?: number;
  /** STATE_FILE override (defaults to process.env.STATE_FILE). */
  stateFile?: string;
  /** Maximum run records kept in memory. */
  maxHistory?: number;
  /** Override piVersion for /healthz (useful in tests). */
  piVersion?: string;
}

export interface RunnerServerInstance {
  server: Server;
  store: RunStore;
  runner: PiRunner;
}

function sendJson(res: ServerResponse, statusCode: number, payload: unknown): void {
  if (res.writableEnded || res.destroyed) return;
  res.writeHead(statusCode, { "Content-Type": "application/json" });
  res.end(JSON.stringify(payload));
}

function sendError(res: ServerResponse, statusCode: number, code: string, message: string): void {
  sendJson(res, statusCode, { error: { code, message } });
}

async function readJsonBody(req: IncomingMessage): Promise<{ ok: true; value: unknown } | { ok: false; status: number; message: string }> {
  const chunks: Buffer[] = [];
  let total = 0;

  for await (const chunk of req) {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    total += buf.length;
    if (total > MAX_BODY_BYTES) {
      return { ok: false, status: 413, message: `request body exceeds ${MAX_BODY_BYTES} bytes` };
    }
    chunks.push(buf);
  }

  const raw = Buffer.concat(chunks).toString("utf8");
  if (!raw.trim()) {
    return { ok: false, status: 400, message: "request body must not be empty" };
  }
  try {
    return { ok: true, value: JSON.parse(raw) };
  } catch {
    return { ok: false, status: 400, message: "invalid JSON body" };
  }
}

async function detectPiVersion(piBin: string): Promise<string> {
  try {
    const { stdout } = await execFileAsync(piBin, ["--version"], { timeout: 5000 });
    return stdout.trim() || "unknown";
  } catch {
    return "unknown";
  }
}

function parseMaxConcurrent(override?: number): number {
  if (override !== undefined) {
    return Math.max(1, Math.floor(override));
  }
  const envVal = Number(process.env.MAX_CONCURRENT);
  if (Number.isFinite(envVal) && envVal >= 1) {
    return Math.floor(envVal);
  }
  return DEFAULT_MAX_CONCURRENT;
}

export function createRunnerServer(options: RunnerServerOptions = {}): RunnerServerInstance {
  const stateFile = options.stateFile !== undefined ? options.stateFile : process.env.STATE_FILE;
  const store = new RunStore({
    maxHistory: options.maxHistory,
    stateFile: stateFile || undefined,
  });
  const runner = new PiRunner(store, options);
  const maxConcurrent = parseMaxConcurrent(options.maxConcurrent);
  const piBin = options.piBin ?? (process.env.PI_BIN || "pi");

  let cachedPiVersion: string | null = options.piVersion ?? null;
  let versionPromise: Promise<string> | null = null;
  const getPiVersion = async (): Promise<string> => {
    if (cachedPiVersion !== null) return cachedPiVersion;
    if (!versionPromise) {
      versionPromise = detectPiVersion(piBin).then((v) => {
        cachedPiVersion = v;
        return v;
      });
    }
    return versionPromise;
  };

  const getExpectedToken = (): string => {
    const raw = options.token !== undefined ? options.token : process.env.PI_RUNNER_TOKEN;
    return (raw ?? "").trim();
  };

  const server = createServer((req, res) => {
    const url = new URL(req.url ?? "/", "http://localhost");
    const method = req.method ?? "GET";

    if (method === "GET" && url.pathname === "/healthz") {
      void getPiVersion()
        .then((piVersion) => {
          sendJson(res, 200, {
            ok: true,
            service: "pi-runner",
            piVersion,
            activeRuns: store.countActive(),
            maxConcurrent,
          });
        })
        .catch(() => {
          sendJson(res, 200, {
            ok: true,
            service: "pi-runner",
            piVersion: "unknown",
            activeRuns: store.countActive(),
            maxConcurrent,
          });
        });
      return;
    }

    // Fail-closed auth on all routes except GET /healthz
    const expectedToken = getExpectedToken();
    if (!expectedToken) {
      sendError(res, 503, "runner_token_missing", "PI_RUNNER_TOKEN is not configured");
      return;
    }
    if (!tokensMatch(req.headers["x-runner-token"], expectedToken)) {
      sendError(res, 401, "unauthorized", "invalid or missing X-Runner-Token");
      return;
    }

    if (method === "POST" && url.pathname === "/v1/runs") {
      void handleCreateRun(req, res, store, runner, maxConcurrent).catch((error: unknown) => {
        console.error("[pi-runner] unhandled error in POST /v1/runs:", error);
        sendError(res, 500, "internal_error", "unhandled error");
      });
      return;
    }

    const runIdMatch = url.pathname.match(/^\/v1\/runs\/([^/]+)$/);
    if (runIdMatch) {
      let id: string;
      try {
        id = decodeURIComponent(runIdMatch[1]);
      } catch {
        sendError(res, 400, "bad_request", "invalid run identifier");
        return;
      }

      if (method === "GET") {
        const record = store.getById(id);
        if (!record) {
          sendError(res, 404, "not_found", "run not found");
          return;
        }
        sendJson(res, 200, record);
        return;
      }

      if (method === "DELETE") {
        void runner
          .cancel(id)
          .then((record) => {
            if (!record) {
              sendError(res, 404, "not_found", "run not found");
              return;
            }
            sendJson(res, 200, { runnerRunId: record.runnerRunId, status: record.status });
          })
          .catch((error: unknown) => {
            console.error("[pi-runner] unhandled error in DELETE /v1/runs/:id:", error);
            sendError(res, 500, "internal_error", "unhandled error");
          });
        return;
      }
    }

    sendError(res, 404, "not_found", "not found");
  });

  return { server, store, runner };
}

async function handleCreateRun(
  req: IncomingMessage,
  res: ServerResponse,
  store: RunStore,
  runner: PiRunner,
  maxConcurrent: number,
): Promise<void> {
  const bodyResult = await readJsonBody(req);
  if (!bodyResult.ok) {
    sendError(res, bodyResult.status, "invalid_request", bodyResult.message);
    return;
  }

  const parsed = validateRunRequest(bodyResult.value);
  if (!parsed.ok) {
    sendError(res, 400, "invalid_request", parsed.message);
    return;
  }

  const runReq = parsed.value;

  // Idempotency: return existing record if runId was already submitted
  const existing = store.getByRunId(runReq.runId);
  if (existing) {
    sendJson(res, existing.status === "running" ? 202 : 200, {
      runnerRunId: existing.runnerRunId,
      runId: existing.runId,
      status: existing.status,
      workBranch: existing.workBranch,
    });
    return;
  }

  // Concurrency guardrail
  if (store.countActive() >= maxConcurrent) {
    sendError(
      res,
      429,
      "too_many_runs",
      `active runs reached MAX_CONCURRENT (${maxConcurrent})`,
    );
    return;
  }

  // Disk guardrail
  const disk = await runner.checkDiskSpace();
  if (!disk.ok) {
    sendError(
      res,
      507,
      "insufficient_storage",
      `free disk ${disk.freeGib} GiB is below MIN_FREE_DISK_GIB (${disk.requiredGib} GiB)`,
    );
    return;
  }

  const record = runner.start(runReq);
  sendJson(res, 202, {
    runnerRunId: record.runnerRunId,
    status: record.status,
    workBranch: record.workBranch,
  });
}

const isMain =
  process.argv[1] !== undefined && import.meta.url === pathToFileURL(process.argv[1]).href;

if (isMain) {
  const token = (process.env.PI_RUNNER_TOKEN ?? "").trim();
  if (!token) {
    console.error("[pi-runner] FATAL: PI_RUNNER_TOKEN is empty; refusing to start (fail-closed).");
    process.exit(1);
  }
  const port = Number(process.env.PORT) || DEFAULT_PORT;
  const instance = createRunnerServer();
  void instance.store.load().then(() => {
    instance.server.listen(port, () => {
      console.log(`pi-runner listening on port ${port}`);
    });
  });
}
