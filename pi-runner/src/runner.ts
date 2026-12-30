import { spawn, type ChildProcess } from "node:child_process";
import { randomUUID } from "node:crypto";
import { chmod, mkdir, rm, statfs, writeFile } from "node:fs/promises";
import { join } from "node:path";
import {
  createCodeupWipMr,
  createGitHubDraftPr,
  detectGitPlatform,
  type FetchLike,
  type ResolvedGitPlatform,
} from "./gitPlatform.js";
import {
  LOGS_TAIL_MAX_CHARS,
  SUMMARY_MAX_CHARS,
  collectSecretsFromRequest,
  createRedactor,
  tailChars,
  truncateChars,
  validateWorkBranch,
  type ModelConfig,
  type RunRequest,
} from "./security.js";
import type { RunRecord, RunStore } from "./store.js";

export const DEFAULT_WORK_ROOT = "/tmp/pi-runs";
export const DEFAULT_MIN_FREE_DISK_GIB = 30;
export const DEFAULT_KILL_GRACE_MS = 5000;
export const DEFAULT_MAX_TEST_SECONDS = 300;
const GIB = 1024 * 1024 * 1024;

export interface StatfsLikeResult {
  bavail: number;
  bsize: number;
}

export interface RunnerOptions {
  workRoot?: string;
  minFreeDiskGib?: number;
  piBin?: string;
  gitBin?: string;
  fetchImpl?: FetchLike;
  statfsImpl?: (path: string) => Promise<StatfsLikeResult>;
  killGraceMs?: number;
  maxTestSeconds?: number;
}

interface ActiveExecution {
  cancelled: boolean;
  child: ChildProcess | null;
  killTimer: NodeJS.Timeout | null;
  donePromise: Promise<void>;
}

interface CommandResult {
  exitCode: number | null;
  signal: NodeJS.Signals | null;
  stdout: string;
  stderr: string;
  timedOut: boolean;
  cancelled: boolean;
}

export function inferPiApi(model: ModelConfig): string {
  if (model.api) return model.api;
  const provider = model.provider.toLowerCase();
  const baseUrl = model.baseUrl.toLowerCase();
  if (provider.includes("anthropic") || baseUrl.includes("anthropic")) {
    return "anthropic-messages";
  }
  if (
    (provider.includes("google") || provider.includes("gemini")) &&
    baseUrl.includes("generativelanguage.googleapis.com")
  ) {
    return "google-generative-ai";
  }
  return "openai-completions";
}

export function buildModelsJson(model: ModelConfig): string {
  const api = inferPiApi(model);
  return JSON.stringify(
    {
      providers: {
        [model.provider]: {
          baseUrl: model.baseUrl,
          apiKey: model.apiKey,
          api,
          models: [
            {
              id: model.id,
              name: model.id,
            },
          ],
        },
      },
    },
    null,
    2,
  );
}

function buildMinimalEnv(extra: Record<string, string | undefined>): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = {
    PATH: process.env.PATH ?? "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
    HOME: process.env.HOME ?? "/tmp",
    LANG: process.env.LANG ?? "C.UTF-8",
    LC_ALL: process.env.LC_ALL ?? "C.UTF-8",
  };
  if (process.env.TMPDIR) env.TMPDIR = process.env.TMPDIR;
  if (process.env.NODE_EXTRA_CA_CERTS) env.NODE_EXTRA_CA_CERTS = process.env.NODE_EXTRA_CA_CERTS;
  for (const [k, v] of Object.entries(extra)) {
    if (v !== undefined) env[k] = v;
  }
  return env;
}

function buildAskpassScript(): string {
  return [
    "#!/bin/sh",
    'case "$1" in',
    '  *Username*|*username*) printf \'%s\\n\' "${PI_GIT_USERNAME:-x-access-token}" ;;',
    '  *) printf \'%s\\n\' "${PI_GIT_TOKEN:-}" ;;',
    "esac",
    "",
  ].join("\n");
}

function killProcessGroup(pid: number, signal: NodeJS.Signals): void {
  try {
    process.kill(-pid, signal);
  } catch {
    try {
      process.kill(pid, signal);
    } catch {
      // process already exited
    }
  }
}

export class PiRunner {
  private readonly store: RunStore;
  private readonly workRoot: string;
  private readonly minFreeDiskGib: number;
  private readonly piBin: string;
  private readonly gitBin: string;
  private readonly fetchImpl: FetchLike;
  private readonly statfsImpl: (path: string) => Promise<StatfsLikeResult>;
  private readonly killGraceMs: number;
  private readonly maxTestSeconds: number;
  private readonly active = new Map<string, ActiveExecution>();

  constructor(store: RunStore, options: RunnerOptions = {}) {
    this.store = store;
    this.workRoot = options.workRoot ?? (process.env.WORK_ROOT || DEFAULT_WORK_ROOT);
    this.minFreeDiskGib =
      options.minFreeDiskGib ??
      (Number.isFinite(Number(process.env.MIN_FREE_DISK_GIB)) && process.env.MIN_FREE_DISK_GIB !== ""
        ? Number(process.env.MIN_FREE_DISK_GIB)
        : DEFAULT_MIN_FREE_DISK_GIB);
    this.piBin = options.piBin ?? (process.env.PI_BIN || "pi");
    this.gitBin = options.gitBin ?? "git";
    this.fetchImpl = options.fetchImpl ?? fetch;
    this.statfsImpl =
      options.statfsImpl ??
      (async (targetPath: string) => {
        const stats = await statfs(targetPath);
        return { bavail: Number(stats.bavail), bsize: Number(stats.bsize) };
      });
    this.killGraceMs = options.killGraceMs ?? DEFAULT_KILL_GRACE_MS;
    this.maxTestSeconds = options.maxTestSeconds ?? DEFAULT_MAX_TEST_SECONDS;
  }

  async checkDiskSpace(): Promise<{ ok: true; freeBytes: number } | { ok: false; freeGib: number; requiredGib: number }> {
    await mkdir(this.workRoot, { recursive: true });
    const stats = await this.statfsImpl(this.workRoot);
    const freeBytes = stats.bavail * stats.bsize;
    const requiredBytes = this.minFreeDiskGib * GIB;
    if (freeBytes < requiredBytes) {
      return {
        ok: false,
        freeGib: Math.floor((freeBytes / GIB) * 100) / 100,
        requiredGib: this.minFreeDiskGib,
      };
    }
    return { ok: true, freeBytes };
  }

  start(req: RunRequest): RunRecord {
    const runnerRunId = randomUUID();
    const startedAt = new Date().toISOString();
    const record: RunRecord = {
      runnerRunId,
      runId: req.runId,
      status: "running",
      workBranch: req.workBranch,
      baseBranch: req.baseBranch,
      commitSha: null,
      mrUrl: null,
      diffSummary: "",
      testSummary: "",
      logsTail: "",
      errorMessage: null,
      durationMs: 0,
      startedAt,
      finishedAt: null,
    };
    this.store.create(record);

    const execState: ActiveExecution = {
      cancelled: false,
      child: null,
      killTimer: null,
      donePromise: Promise.resolve(),
    };
    this.active.set(runnerRunId, execState);

    execState.donePromise = this.execute(runnerRunId, req, Date.now(), execState).finally(() => {
      if (execState.killTimer) {
        clearTimeout(execState.killTimer);
        execState.killTimer = null;
      }
      this.active.delete(runnerRunId);
    });

    return record;
  }

  async cancel(id: string): Promise<RunRecord | undefined> {
    const existing = this.store.getById(id);
    if (!existing) return undefined;

    const execState = this.active.get(existing.runnerRunId);
    if (!execState || existing.status !== "running") {
      return existing;
    }

    execState.cancelled = true;
    if (execState.child && execState.child.pid) {
      const pid = execState.child.pid;
      killProcessGroup(pid, "SIGTERM");
      if (!execState.killTimer) {
        execState.killTimer = setTimeout(() => {
          killProcessGroup(pid, "SIGKILL");
        }, this.killGraceMs);
        execState.killTimer.unref();
      }
    }

    await Promise.race([
      execState.donePromise,
      new Promise<void>((resolve) => setTimeout(resolve, this.killGraceMs + 1000).unref()),
    ]);

    return this.store.getById(existing.runnerRunId);
  }

  async waitFor(runnerRunId: string): Promise<void> {
    const execState = this.active.get(runnerRunId);
    if (execState) {
      await execState.donePromise;
    }
  }

  private async execute(
    runnerRunId: string,
    req: RunRequest,
    startedAtMs: number,
    execState: ActiveExecution,
  ): Promise<void> {
    const redact = createRedactor(collectSecretsFromRequest(req));
    const runRoot = join(this.workRoot, runnerRunId);
    const repoDir = join(runRoot, "repo");
    const agentDir = join(runRoot, "agent");
    const askpassPath = join(runRoot, "git-askpass.sh");
    const deadlineMs = startedAtMs + req.timeoutSeconds * 1000;

    let logs = "";
    let diffSummary = "";
    let testSummary = "";
    let commitSha: string | null = null;
    let mrUrl: string | null = null;

    const appendLog = (chunk: string) => {
      if (!chunk) return;
      logs = tailChars(logs + redact(chunk), LOGS_TAIL_MAX_CHARS);
      this.store.update(runnerRunId, {
        logsTail: logs,
        durationMs: Date.now() - startedAtMs,
      });
    };

    const finish = (status: "succeeded" | "failed" | "cancelled", errorMessage: string | null) => {
      this.store.update(
        runnerRunId,
        {
          status,
          commitSha,
          mrUrl,
          diffSummary: diffSummary ? truncateChars(redact(diffSummary), SUMMARY_MAX_CHARS) : "",
          testSummary: testSummary ? truncateChars(redact(testSummary), SUMMARY_MAX_CHARS) : "",
          logsTail: tailChars(redact(logs), LOGS_TAIL_MAX_CHARS),
          errorMessage: errorMessage ? redact(errorMessage) : null,
          durationMs: Date.now() - startedAtMs,
          finishedAt: new Date().toISOString(),
        },
        true,
      );
    };

    const remainingMs = () => Math.max(1000, deadlineMs - Date.now());

    const platform: ResolvedGitPlatform = detectGitPlatform(req.repoUrl, req.gitPlatform);

    const gitEnv = (): NodeJS.ProcessEnv => {
      const extra: Record<string, string | undefined> = {
        GIT_TERMINAL_PROMPT: "0",
        GIT_CONFIG_NOSYSTEM: "1",
      };
      if (req.gitAuth?.token) {
        extra.GIT_ASKPASS = askpassPath;
        extra.PI_GIT_USERNAME =
          req.gitAuth.username || (platform === "github" ? "x-access-token" : "oauth2");
        extra.PI_GIT_TOKEN = req.gitAuth.token;
      }
      return buildMinimalEnv(extra);
    };

    try {
      // 1. Create isolated workspace
      await mkdir(repoDir, { recursive: true, mode: 0o700 });
      await mkdir(agentDir, { recursive: true, mode: 0o700 });

      // 2. Write models.json (strict chmod 600)
      const modelsPath = join(agentDir, "models.json");
      await writeFile(modelsPath, buildModelsJson(req.model), { encoding: "utf8", mode: 0o600 });
      await chmod(modelsPath, 0o600);

      // Prepare GIT_ASKPASS helper without embedding secrets in the script or URL
      if (req.gitAuth?.token) {
        await writeFile(askpassPath, buildAskpassScript(), { encoding: "utf8", mode: 0o700 });
        await chmod(askpassPath, 0o700);
      }

      if (execState.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }

      // 3. Shallow clone
      appendLog(`[clone] cloning ${req.repoUrl} (branch: ${req.baseBranch})\n`);
      const cloneRes = await this.runSubprocess(
        this.gitBin,
        ["clone", "--depth", "1", "--branch", req.baseBranch, req.repoUrl, repoDir],
        {
          cwd: runRoot,
          env: gitEnv(),
          timeoutMs: remainingMs(),
          execState,
          onData: appendLog,
        },
      );
      if (cloneRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (cloneRes.timedOut || cloneRes.exitCode !== 0) {
        finish(
          "failed",
          cloneRes.timedOut
            ? "克隆仓库超时"
            : `克隆仓库失败 (exit ${cloneRes.exitCode ?? cloneRes.signal})`,
        );
        return;
      }

      await this.runSubprocess(this.gitBin, ["config", "user.name", "hepai-bot"], {
        cwd: repoDir,
        env: gitEnv(),
        timeoutMs: remainingMs(),
        execState,
      });
      await this.runSubprocess(
        this.gitBin,
        ["config", "user.email", "hepai-bot@users.noreply.github.com"],
        {
          cwd: repoDir,
          env: gitEnv(),
          timeoutMs: remainingMs(),
          execState,
        },
      );

      // 4. Create isolated work branch
      const checkoutRes = await this.runSubprocess(
        this.gitBin,
        ["checkout", "-b", req.workBranch],
        {
          cwd: repoDir,
          env: gitEnv(),
          timeoutMs: remainingMs(),
          execState,
          onData: appendLog,
        },
      );
      if (checkoutRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (checkoutRes.exitCode !== 0) {
        finish("failed", `创建分支 ${req.workBranch} 失败`);
        return;
      }

      // 5. Run pi CLI in isolated process group with clean minimal env (no runner/git/yunxiao secrets)
      const piArgs = [
        "--print",
        "--mode",
        "json",
        "--no-session",
        "--no-mcp",
        "--no-extensions",
        "--provider",
        req.model.provider,
        "--model",
        req.model.id,
      ];
      if (req.systemPrompt) {
        piArgs.push("--system-prompt", req.systemPrompt);
      }
      piArgs.push("--", req.prompt);

      const piEnv = buildMinimalEnv({
        PI_CODING_AGENT_DIR: agentDir,
        TMPDIR: runRoot,
        HTTPS_PROXY: req.model.proxy,
        HTTP_PROXY: req.model.proxy,
        https_proxy: req.model.proxy,
        http_proxy: req.model.proxy,
      });

      appendLog(`[pi] starting ${req.model.provider}/${req.model.id}\n`);
      const piRes = await this.runSubprocess(this.piBin, piArgs, {
        cwd: repoDir,
        env: piEnv,
        timeoutMs: remainingMs(),
        execState,
        onData: appendLog,
      });
      if (piRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (piRes.timedOut) {
        finish("failed", "Pi 执行超时");
        return;
      }
      if (piRes.exitCode !== 0) {
        finish("failed", `Pi 执行失败 (exit ${piRes.exitCode ?? piRes.signal})`);
        return;
      }

      // 6. Verify changed files & workDir scope
      const changedFiles = await this.collectChangedFiles(repoDir, gitEnv(), execState, remainingMs());
      if (execState.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (changedFiles.length === 0) {
        finish("failed", "Pi 未产生代码变更");
        return;
      }

      diffSummary = await this.buildDiffSummary(repoDir, changedFiles, gitEnv(), execState, remainingMs());

      if (req.workDir) {
        const prefix = `${req.workDir}/`;
        const outside = changedFiles.filter((file) => !file.startsWith(prefix));
        if (outside.length > 0) {
          finish(
            "failed",
            `变更越界：仅允许修改 ${prefix}，检测到越界文件: ${outside.slice(0, 10).join(", ")}`,
          );
          return;
        }
      }

      // 7. Run optional testCommand (reject push if non-zero)
      if (req.testCommand) {
        appendLog(`[test] running: ${req.testCommand}\n`);
        const testTimeoutMs = Math.min(remainingMs(), this.maxTestSeconds * 1000);
        const testRes = await this.runSubprocess("sh", ["-c", req.testCommand], {
          cwd: repoDir,
          env: buildMinimalEnv({
            TMPDIR: runRoot,
            CI: "true",
          }),
          timeoutMs: testTimeoutMs,
          execState,
          onData: appendLog,
        });
        const combinedTest = `${testRes.stdout}${testRes.stderr ? `\n${testRes.stderr}` : ""}`.trim();
        testSummary = truncateChars(
          redact(
            `exit=${testRes.exitCode ?? testRes.signal ?? "unknown"}${testRes.timedOut ? " (timed out)" : ""}\n${tailChars(combinedTest, SUMMARY_MAX_CHARS - 128)}`,
          ),
          SUMMARY_MAX_CHARS,
        );
        if (testRes.cancelled) {
          finish("cancelled", "任务已取消");
          return;
        }
        if (testRes.timedOut || testRes.exitCode !== 0) {
          finish(
            "failed",
            testRes.timedOut
              ? "测试命令执行超时，已拒绝推送"
              : `测试命令失败 (exit ${testRes.exitCode ?? testRes.signal})，已拒绝推送`,
          );
          return;
        }
      }

      // 8. Stage, commit, double-check ^ai/ branch lock, push
      const addRes = await this.runSubprocess(this.gitBin, ["add", "-A"], {
        cwd: repoDir,
        env: gitEnv(),
        timeoutMs: remainingMs(),
        execState,
        onData: appendLog,
      });
      if (addRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (addRes.exitCode !== 0) {
        finish("failed", "git add 失败");
        return;
      }

      const commitRes = await this.runSubprocess(
        this.gitBin,
        ["commit", "-m", `ai: ${req.title}`],
        {
          cwd: repoDir,
          env: gitEnv(),
          timeoutMs: remainingMs(),
          execState,
          onData: appendLog,
        },
      );
      if (commitRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (commitRes.exitCode !== 0) {
        finish("failed", `git commit 失败 (exit ${commitRes.exitCode ?? commitRes.signal})`);
        return;
      }

      const shaRes = await this.runSubprocess(this.gitBin, ["rev-parse", "HEAD"], {
        cwd: repoDir,
        env: gitEnv(),
        timeoutMs: remainingMs(),
        execState,
      });
      if (shaRes.exitCode === 0) {
        commitSha = shaRes.stdout.trim() || null;
      }

      const branchGuardErr = validateWorkBranch(req.workBranch);
      if (branchGuardErr) {
        finish("failed", `安全校验失败，拒绝推送分支: ${branchGuardErr}`);
        return;
      }

      appendLog(`[push] pushing HEAD:${req.workBranch}\n`);
      const pushRes = await this.runSubprocess(
        this.gitBin,
        ["push", "origin", `HEAD:${req.workBranch}`],
        {
          cwd: repoDir,
          env: gitEnv(),
          timeoutMs: remainingMs(),
          execState,
          onData: appendLog,
        },
      );
      if (pushRes.cancelled) {
        finish("cancelled", "任务已取消");
        return;
      }
      if (pushRes.timedOut || pushRes.exitCode !== 0) {
        finish(
          "failed",
          pushRes.timedOut
            ? "推送分支超时"
            : `推送分支失败 (exit ${pushRes.exitCode ?? pushRes.signal})`,
        );
        return;
      }

      // 9. Create Draft PR / WIP MR
      const description = this.buildMrDescription(req, commitSha, diffSummary, testSummary);
      if (platform === "github") {
        if (req.gitAuth?.token) {
          appendLog("[pr] creating GitHub Draft PR\n");
          mrUrl = await createGitHubDraftPr(
            {
              repoUrl: req.repoUrl,
              head: req.workBranch,
              base: req.baseBranch,
              title: req.title,
              body: description,
              token: req.gitAuth.token,
            },
            this.fetchImpl,
          );
          appendLog(`[pr] created: ${mrUrl}\n`);
        } else {
          appendLog("[pr] skipped GitHub Draft PR (missing gitAuth.token)\n");
        }
      } else if (platform === "yunxiao") {
        if (req.yunxiao?.token || req.gitAuth?.token) {
          appendLog("[mr] creating Codeup WIP MR\n");
          mrUrl = await createCodeupWipMr(
            {
              repoUrl: req.repoUrl,
              sourceBranch: req.workBranch,
              targetBranch: req.baseBranch,
              title: req.title,
              description,
              yunxiao: req.yunxiao,
              gitToken: req.gitAuth?.token,
            },
            this.fetchImpl,
          );
          appendLog(`[mr] created: ${mrUrl}\n`);
        } else {
          appendLog("[mr] skipped Codeup WIP MR (missing yunxiao.token/gitAuth.token)\n");
        }
      } else {
        appendLog("[mr] skipped MR creation (unrecognized git platform)\n");
      }

      finish("succeeded", null);
    } catch (error: unknown) {
      if (execState.cancelled) {
        finish("cancelled", "任务已取消");
      } else {
        const message = error instanceof Error ? error.message : String(error);
        finish("failed", message);
      }
    } finally {
      // 10. Unconditionally delete isolated workspace so tokens/clones never linger
      try {
        await rm(runRoot, { recursive: true, force: true });
      } catch (cleanupErr: unknown) {
        console.error("[pi-runner] failed to remove temp dir:", runRoot, cleanupErr);
      }
    }
  }

  private async collectChangedFiles(
    repoDir: string,
    env: NodeJS.ProcessEnv,
    execState: ActiveExecution,
    timeoutMs: number,
  ): Promise<string[]> {
    const cmds = [
      ["diff", "--name-only", "-z"],
      ["diff", "--cached", "--name-only", "-z"],
      ["ls-files", "--others", "--exclude-standard", "-z"],
    ];
    const files = new Set<string>();
    for (const args of cmds) {
      const res = await this.runSubprocess(this.gitBin, args, {
        cwd: repoDir,
        env,
        timeoutMs,
        execState,
      });
      if (res.exitCode !== 0) {
        throw new Error(`git ${args.join(" ")} failed (exit ${res.exitCode ?? res.signal})`);
      }
      for (const entry of res.stdout.split("\0")) {
        if (entry) files.add(entry);
      }
    }
    return Array.from(files).sort();
  }

  private async buildDiffSummary(
    repoDir: string,
    changedFiles: string[],
    env: NodeJS.ProcessEnv,
    execState: ActiveExecution,
    timeoutMs: number,
  ): Promise<string> {
    const statRes = await this.runSubprocess(this.gitBin, ["diff", "--stat"], {
      cwd: repoDir,
      env,
      timeoutMs,
      execState,
    });
    const untrackedRes = await this.runSubprocess(
      this.gitBin,
      ["ls-files", "--others", "--exclude-standard"],
      { cwd: repoDir, env, timeoutMs, execState },
    );
    const parts: string[] = [];
    if (statRes.stdout.trim()) parts.push(statRes.stdout.trim());
    const untracked = untrackedRes.stdout
      .split("\n")
      .map((l) => l.trim())
      .filter(Boolean);
    if (untracked.length > 0) {
      parts.push(`New files (${untracked.length}):\n${untracked.join("\n")}`);
    }
    if (parts.length === 0) {
      parts.push(`Changed files (${changedFiles.length}):\n${changedFiles.join("\n")}`);
    }
    return parts.join("\n\n");
  }

  private buildMrDescription(
    req: RunRequest,
    commitSha: string | null,
    diffSummary: string,
    testSummary: string,
  ): string {
    const lines = [
      `自动生成草稿变更（合拍 pi-runner，runId: \`${req.runId}\`）`,
      "",
      `- 目标分支：\`${req.baseBranch}\``,
      `- 工作分支：\`${req.workBranch}\``,
    ];
    if (commitSha) lines.push(`- 提交：\`${commitSha}\``);
    if (diffSummary) {
      lines.push("", "## 变更摘要", "```text", truncateChars(diffSummary, 2000), "```");
    }
    if (testSummary) {
      lines.push("", "## 测试结果", "```text", truncateChars(testSummary, 1500), "```");
    }
    lines.push("", "> 请人工审查后再决定是否合并。");
    return lines.join("\n");
  }

  private runSubprocess(
    cmd: string,
    args: string[],
    options: {
      cwd: string;
      env: NodeJS.ProcessEnv;
      timeoutMs: number;
      execState: ActiveExecution;
      onData?: (chunk: string) => void;
    },
  ): Promise<CommandResult> {
    if (options.execState.cancelled) {
      return Promise.resolve({
        exitCode: null,
        signal: null,
        stdout: "",
        stderr: "",
        timedOut: false,
        cancelled: true,
      });
    }

    return new Promise((resolve, reject) => {
      let child: ChildProcess;
      try {
        child = spawn(cmd, args, {
          cwd: options.cwd,
          env: options.env,
          stdio: ["ignore", "pipe", "pipe"],
          detached: true,
        });
      } catch (error) {
        reject(error);
        return;
      }

      options.execState.child = child;
      let stdout = "";
      let stderr = "";
      let timedOut = false;
      let settled = false;
      let localKillTimer: NodeJS.Timeout | null = null;

      const triggerKill = () => {
        if (!child.pid) return;
        killProcessGroup(child.pid, "SIGTERM");
        if (!localKillTimer) {
          localKillTimer = setTimeout(() => {
            if (child.pid) killProcessGroup(child.pid, "SIGKILL");
          }, this.killGraceMs);
          localKillTimer.unref();
        }
      };

      const timeoutTimer = setTimeout(() => {
        timedOut = true;
        triggerKill();
      }, Math.max(100, options.timeoutMs));
      timeoutTimer.unref();

      const capBuffer = (buf: string, chunk: string) => {
        const next = buf + chunk;
        return next.length > 1_000_000 ? next.slice(next.length - 1_000_000) : next;
      };

      child.stdout?.setEncoding("utf8");
      child.stdout?.on("data", (chunk: string) => {
        stdout = capBuffer(stdout, chunk);
        options.onData?.(chunk);
      });

      child.stderr?.setEncoding("utf8");
      child.stderr?.on("data", (chunk: string) => {
        stderr = capBuffer(stderr, chunk);
        options.onData?.(chunk);
      });

      const done = (result: CommandResult) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeoutTimer);
        if (localKillTimer) clearTimeout(localKillTimer);
        if (options.execState.child === child) {
          options.execState.child = null;
        }
        resolve(result);
      };

      child.on("error", (error: Error) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeoutTimer);
        if (localKillTimer) clearTimeout(localKillTimer);
        if (options.execState.child === child) {
          options.execState.child = null;
        }
        reject(error);
      });

      child.on("close", (exitCode, signal) => {
        done({
          exitCode,
          signal,
          stdout,
          stderr,
          timedOut,
          cancelled: options.execState.cancelled,
        });
      });

      if (options.execState.cancelled) {
        triggerKill();
      }
    });
  }
}
