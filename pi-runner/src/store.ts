import { chmod, mkdir, readFile, rename, writeFile } from "node:fs/promises";
import { dirname } from "node:path";
import { LOGS_TAIL_MAX_CHARS, createRedactor, tailChars } from "./security.js";

export type RunStatus = "running" | "succeeded" | "failed" | "cancelled";

export interface RunRecord {
  runnerRunId: string;
  runId: string;
  status: RunStatus;
  workBranch: string;
  baseBranch: string;
  commitSha: string | null;
  mrUrl: string | null;
  diffSummary: string;
  testSummary: string;
  logsTail: string;
  errorMessage: string | null;
  durationMs: number;
  startedAt: string;
  finishedAt: string | null;
}

export const MAX_RUN_HISTORY = 100;

const genericRedact = createRedactor([]);

export class RunStore {
  private readonly records = new Map<string, RunRecord>();
  private readonly byRunId = new Map<string, string>();
  private readonly maxHistory: number;
  private readonly stateFile?: string;
  private persistChain: Promise<void> = Promise.resolve();

  constructor(options: { maxHistory?: number; stateFile?: string } = {}) {
    this.maxHistory = options.maxHistory ?? MAX_RUN_HISTORY;
    this.stateFile = options.stateFile?.trim() || undefined;
  }

  async load(): Promise<void> {
    if (!this.stateFile) return;
    let raw: string;
    try {
      raw = await readFile(this.stateFile, "utf8");
    } catch (error: unknown) {
      if ((error as NodeJS.ErrnoException).code === "ENOENT") return;
      console.error("[pi-runner] failed to load state file:", error);
      return;
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch (error: unknown) {
      console.error("[pi-runner] invalid JSON in state file:", error);
      return;
    }

    if (!Array.isArray(parsed)) return;
    const now = new Date().toISOString();
    let changed = false;

    for (const item of parsed) {
      if (!item || typeof item !== "object") continue;
      const entry = item as Partial<RunRecord>;
      if (typeof entry.runnerRunId !== "string" || typeof entry.runId !== "string") continue;

      const isStaleRunning = entry.status === "running";
      const record: RunRecord = {
        runnerRunId: entry.runnerRunId,
        runId: entry.runId,
        status: isStaleRunning ? "failed" : (entry.status ?? "failed"),
        workBranch: typeof entry.workBranch === "string" ? entry.workBranch : "",
        baseBranch: typeof entry.baseBranch === "string" ? entry.baseBranch : "main",
        commitSha: typeof entry.commitSha === "string" ? entry.commitSha : null,
        mrUrl: typeof entry.mrUrl === "string" ? entry.mrUrl : null,
        diffSummary: typeof entry.diffSummary === "string" ? genericRedact(entry.diffSummary) : "",
        testSummary: typeof entry.testSummary === "string" ? genericRedact(entry.testSummary) : "",
        logsTail:
          typeof entry.logsTail === "string"
            ? tailChars(genericRedact(entry.logsTail), LOGS_TAIL_MAX_CHARS)
            : "",
        errorMessage: isStaleRunning
          ? "服务重启导致任务中断"
          : typeof entry.errorMessage === "string"
            ? genericRedact(entry.errorMessage)
            : null,
        durationMs: typeof entry.durationMs === "number" ? entry.durationMs : 0,
        startedAt: typeof entry.startedAt === "string" ? entry.startedAt : now,
        finishedAt: isStaleRunning
          ? now
          : typeof entry.finishedAt === "string"
            ? entry.finishedAt
            : null,
      };
      if (isStaleRunning) changed = true;
      this.records.set(record.runnerRunId, record);
      this.byRunId.set(record.runId, record.runnerRunId);
    }

    this.evictIfNeeded();
    if (changed) {
      await this.persist();
    }
  }

  getById(id: string): RunRecord | undefined {
    const direct = this.records.get(id);
    if (direct) return this.clone(direct);
    const mapped = this.byRunId.get(id);
    if (!mapped) return undefined;
    const found = this.records.get(mapped);
    return found ? this.clone(found) : undefined;
  }

  getByRunId(runId: string): RunRecord | undefined {
    const runnerRunId = this.byRunId.get(runId);
    if (!runnerRunId) return undefined;
    const record = this.records.get(runnerRunId);
    return record ? this.clone(record) : undefined;
  }

  create(record: RunRecord): void {
    this.records.set(record.runnerRunId, this.clone(record));
    this.byRunId.set(record.runId, record.runnerRunId);
    this.evictIfNeeded();
    void this.persist();
  }

  update(runnerRunId: string, patch: Partial<RunRecord>, persistNow = false): RunRecord | undefined {
    const existing = this.records.get(runnerRunId);
    if (!existing) return undefined;
    const next: RunRecord = {
      ...existing,
      ...patch,
      runnerRunId: existing.runnerRunId,
      runId: existing.runId,
    };
    next.logsTail = tailChars(next.logsTail, LOGS_TAIL_MAX_CHARS);
    this.records.set(runnerRunId, next);
    if (persistNow) {
      void this.persist();
    }
    return this.clone(next);
  }

  countActive(): number {
    let active = 0;
    for (const record of this.records.values()) {
      if (record.status === "running") active += 1;
    }
    return active;
  }

  async flush(): Promise<void> {
    await this.persistChain;
  }

  private evictIfNeeded(): void {
    if (this.records.size <= this.maxHistory) return;
    for (const [id, record] of this.records) {
      if (this.records.size <= this.maxHistory) break;
      if (record.status === "running") continue;
      this.records.delete(id);
      if (this.byRunId.get(record.runId) === id) {
        this.byRunId.delete(record.runId);
      }
    }
  }

  private persist(): Promise<void> {
    if (!this.stateFile) return Promise.resolve();
    const file = this.stateFile;
    const snapshot = JSON.stringify(Array.from(this.records.values()), null, 2);
    this.persistChain = this.persistChain
      .then(async () => {
        await mkdir(dirname(file), { recursive: true });
        const tmpFile = `${file}.tmp.${process.pid}`;
        await writeFile(tmpFile, snapshot, { encoding: "utf8", mode: 0o600 });
        await chmod(tmpFile, 0o600);
        await rename(tmpFile, file);
      })
      .catch((error: unknown) => {
        console.error("[pi-runner] failed to persist state file:", error);
      });
    return this.persistChain;
  }

  private clone(record: RunRecord): RunRecord {
    return { ...record };
  }
}
