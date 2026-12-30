import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { chmodSync, existsSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { request, type IncomingMessage, type Server } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, it } from "node:test";
import {
  createCodeupWipMr,
  createGitHubDraftPr,
  detectGitPlatform,
  parseCodeupRepo,
  parseGitHubRepo,
} from "../gitPlatform.js";
import { buildModelsJson, inferPiApi } from "../runner.js";
import {
  clampTimeoutSeconds,
  createRedactor,
  validateBaseBranch,
  validateRepoUrl,
  validateWorkBranch,
  validateWorkDir,
} from "../security.js";
import { createRunnerServer } from "../server.js";

const TEST_TOKEN = "runner-secret-token-for-unit-tests";

interface HttpResult {
  status: number | undefined;
  body: string;
  json: any;
}

function httpCall(
  server: Server,
  method: string,
  path: string,
  options: { body?: unknown; headers?: Record<string, string> } = {},
): Promise<HttpResult> {
  const addr = server.address();
  if (!addr || typeof addr === "string") {
    throw new Error("server is not listening on a TCP port");
  }
  const payload = options.body !== undefined ? JSON.stringify(options.body) : undefined;
  return new Promise((resolve, reject) => {
    const req = request(
      {
        hostname: "127.0.0.1",
        port: addr.port,
        path,
        method,
        headers: {
          ...(payload !== undefined ? { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(payload) } : {}),
          ...options.headers,
        },
      },
      (res: IncomingMessage) => {
        const chunks: Buffer[] = [];
        res.on("data", (c) => chunks.push(Buffer.isBuffer(c) ? c : Buffer.from(c)));
        res.on("end", () => {
          const body = Buffer.concat(chunks).toString("utf8");
          let json: any = undefined;
          try {
            json = body ? JSON.parse(body) : undefined;
          } catch {
            // non-JSON
          }
          resolve({ status: res.statusCode, body, json });
        });
      },
    );
    req.on("error", reject);
    if (payload !== undefined) req.write(payload);
    req.end();
  });
}

async function listen(server: Server): Promise<void> {
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
}

async function close(server: Server): Promise<void> {
  await new Promise<void>((resolve) => server.close(() => resolve()));
}

function validRunBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    runId: "run-001",
    title: "Add health metric",
    repoUrl: "https://github.com/acme/demo-repo.git",
    baseBranch: "main",
    workBranch: "ai/add-health-metric",
    prompt: "Implement the requested change",
    model: {
      provider: "custom-openai",
      id: "gpt-test",
      baseUrl: "https://api.example.com/v1",
      apiKey: "sk-live-secret-1234567890",
    },
    gitAuth: {
      token: "ghp_secretTokenValue1234567890abcdef",
    },
    ...overrides,
  };
}

function createTempBareAndWorkingGitRepo(root: string): { bareRepo: string; workRepo: string } {
  const bareRepo = join(root, "origin.git");
  const workRepo = join(root, "seed");
  execFileSync("git", ["init", "--bare", "-b", "main", bareRepo]);
  execFileSync("git", ["clone", bareRepo, workRepo]);
  execFileSync("git", ["config", "user.name", "seed"], { cwd: workRepo });
  execFileSync("git", ["config", "user.email", "seed@example.com"], { cwd: workRepo });
  writeFileSync(join(workRepo, "README.md"), "# demo\n", "utf8");
  execFileSync("mkdir", ["-p", join(workRepo, "src")]);
  writeFileSync(join(workRepo, "src", "app.ts"), "export const ok = true;\n", "utf8");
  execFileSync("git", ["add", "-A"], { cwd: workRepo });
  execFileSync("git", ["commit", "-m", "init"], { cwd: workRepo });
  execFileSync("git", ["push", "origin", "main"], { cwd: workRepo });
  return { bareRepo, workRepo };
}

function createGitWrapperScript(root: string, fakeHttpsUrl: string, localBareRepo: string): string {
  const wrapperPath = join(root, "fake-git.sh");
  const realGit = execFileSync("which", ["git"], { encoding: "utf8" }).trim();
  const script = [
    "#!/bin/sh",
    `REAL_GIT="${realGit}"`,
    `FAKE_URL="${fakeHttpsUrl}"`,
    `LOCAL_REPO="${localBareRepo}"`,
    'if [ "$1" = "clone" ]; then',
    '  args=""',
    '  for a in "$@"; do',
    '    if [ "$a" = "$FAKE_URL" ]; then',
    '      shift',
    '      set -- "$@" "$LOCAL_REPO"',
    "    else",
    '      shift',
    '      set -- "$@" "$a"',
    "    fi",
    "  done",
    '  exec "$REAL_GIT" "$@"',
    "fi",
    'exec "$REAL_GIT" "$@"',
    "",
  ].join("\n");
  writeFileSync(wrapperPath, script, "utf8");
  chmodSync(wrapperPath, 0o755);
  return wrapperPath;
}

function createFakePiScript(root: string, body: string): string {
  const scriptPath = join(root, "fake-pi.sh");
  writeFileSync(scriptPath, `#!/bin/sh\n${body}\n`, "utf8");
  chmodSync(scriptPath, 0o755);
  return scriptPath;
}

const tempDirs: string[] = [];
function makeTempDir(prefix: string): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    rmSync(dir, { recursive: true, force: true });
  }
});

describe("security validations", () => {
  it("validates workBranch strictly under ^ai/ and rejects protected/dangerous refs", () => {
    assert.equal(validateWorkBranch("ai/fix-login"), null);
    assert.equal(validateWorkBranch("ai/feature/sub-task_1.2"), null);

    assert.ok(validateWorkBranch("main"));
    assert.ok(validateWorkBranch("master"));
    assert.ok(validateWorkBranch("release/v1.0"));
    assert.ok(validateWorkBranch("feat/not-ai"));
    assert.ok(validateWorkBranch("ai/"));
    assert.ok(validateWorkBranch("ai/.hidden"));
    assert.ok(validateWorkBranch("ai/foo..bar"));
    assert.ok(validateWorkBranch("ai/foo//bar"));
    assert.ok(validateWorkBranch("ai/foo/.bar"));
    assert.ok(validateWorkBranch("ai/foo.lock"));
    assert.ok(validateWorkBranch("ai/foo.lock/bar"));
    assert.ok(validateWorkBranch("ai/foo/"));
    assert.ok(validateWorkBranch("ai/foo."));
    assert.ok(validateWorkBranch("ai/bad\nname"));
  });

  it("validates repoUrl strictly https without credentials or control chars", () => {
    assert.equal(validateRepoUrl("https://github.com/acme/repo.git"), null);
    assert.equal(validateRepoUrl("https://codeup.aliyun.com/org/group/repo.git"), null);

    assert.ok(validateRepoUrl("http://github.com/acme/repo.git"));
    assert.ok(validateRepoUrl("git@github.com:acme/repo.git"));
    assert.ok(validateRepoUrl("file:///tmp/repo.git"));
    assert.ok(validateRepoUrl("https://user:pass@github.com/acme/repo.git"));
    assert.ok(validateRepoUrl("https://token@github.com/acme/repo.git"));
    assert.ok(validateRepoUrl("https://github.com/acme/repo.git?token=abc"));
    assert.ok(validateRepoUrl("https://github.com/acme/repo.git\n"));
  });

  it("validates workDir as relative safe path", () => {
    assert.deepEqual(validateWorkDir(undefined), { ok: true, value: undefined });
    assert.deepEqual(validateWorkDir("  "), { ok: true, value: undefined });
    assert.deepEqual(validateWorkDir("src/modules"), { ok: true, value: "src/modules" });
    assert.deepEqual(validateWorkDir("./src/./modules/"), { ok: true, value: "src/modules" });

    assert.equal(validateWorkDir("/etc/passwd").ok, false);
    assert.equal(validateWorkDir("../outside").ok, false);
    assert.equal(validateWorkDir("src/../../outside").ok, false);
    assert.equal(validateWorkDir("src\\.git").ok, false);
    assert.equal(validateWorkDir(".git/config").ok, false);
    assert.equal(validateWorkDir("C:/repo").ok, false);
  });

  it("validates baseBranch and clamps timeoutSeconds", () => {
    assert.equal(validateBaseBranch("main"), null);
    assert.equal(validateBaseBranch("release/2026.12"), null);
    assert.ok(validateBaseBranch("-evil"));
    assert.ok(validateBaseBranch("a..b"));
    assert.ok(validateBaseBranch("a.lock"));

    assert.deepEqual(clampTimeoutSeconds(undefined), { ok: true, value: 900 });
    assert.deepEqual(clampTimeoutSeconds(5), { ok: true, value: 60 });
    assert.deepEqual(clampTimeoutSeconds(99999), { ok: true, value: 3600 });
    assert.deepEqual(clampTimeoutSeconds(300.9), { ok: true, value: 300 });
    assert.equal(clampTimeoutSeconds(Number.NaN).ok, false);
  });

  it("redacts explicit secrets and common auth/key patterns", () => {
    const redact = createRedactor(["my-custom-api-key-999", "my-git-token-888", "my-yx-token-777"]);
    const input = [
      "apiKey=my-custom-api-key-999",
      "git=my-git-token-888",
      "yx=my-yx-token-777",
      "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
      "Authorization: Basic dXNlcjpwYXNz",
      "x-yunxiao-token: pt-1234567890abcdef",
      "x-runner-token: another-secret-val",
      "key=sk-proj1234567890abcdef",
      "pat=ghp_1234567890abcdef1234",
      "url=https://alice:s3cr3t@github.com/acme/repo.git",
    ].join("\n");

    const output = redact(input);
    for (const leaked of [
      "my-custom-api-key-999",
      "my-git-token-888",
      "my-yx-token-777",
      "eyJhbGciOiJIUzI1NiJ9",
      "dXNlcjpwYXNz",
      "pt-1234567890abcdef",
      "another-secret-val",
      "sk-proj1234567890abcdef",
      "ghp_1234567890abcdef1234",
      "alice:s3cr3t",
    ]) {
      assert.equal(output.includes(leaked), false, `expected secret to be redacted: ${leaked}`);
    }
    assert.match(output, /Bearer \[REDACTED\]/);
    assert.match(output, /Basic \[REDACTED\]/);
  });

  it("builds models.json with inferred protocol", () => {
    assert.equal(
      inferPiApi({ provider: "anthropic", id: "claude-sonnet", baseUrl: "https://api.anthropic.com", apiKey: "k" }),
      "anthropic-messages",
    );
    assert.equal(
      inferPiApi({ provider: "deepseek", id: "deepseek-chat", baseUrl: "https://api.deepseek.com", apiKey: "k" }),
      "openai-completions",
    );
    const parsed = JSON.parse(
      buildModelsJson({
        provider: "zhipu",
        id: "glm-5",
        baseUrl: "https://open.bigmodel.cn/api/paas/v4",
        apiKey: "sk-abc",
      }),
    );
    assert.equal(parsed.providers.zhipu.api, "openai-completions");
    assert.equal(parsed.providers.zhipu.apiKey, "sk-abc");
    assert.equal(parsed.providers.zhipu.models[0].id, "glm-5");
  });
});

describe("gitPlatform integrations", () => {
  it("parses GitHub and Codeup URLs and auto-detects platform", () => {
    assert.equal(detectGitPlatform("https://github.com/acme/repo.git", "auto"), "github");
    assert.equal(detectGitPlatform("https://codeup.aliyun.com/org/team/repo.git", "auto"), "yunxiao");
    assert.equal(detectGitPlatform("https://gitlab.example.com/org/repo.git", "auto"), null);
    assert.equal(detectGitPlatform("https://gitlab.example.com/org/repo.git", "github"), "github");

    assert.deepEqual(parseGitHubRepo("https://github.com/acme/demo-repo.git"), {
      owner: "acme",
      repo: "demo-repo",
    });
    assert.deepEqual(parseCodeupRepo("https://codeup.aliyun.com/my-org/group/sub/service.git"), {
      pathWithNamespace: "my-org/group/sub/service",
    });
    assert.throws(() => parseGitHubRepo("https://github.com/only-owner"));
    assert.throws(() => parseCodeupRepo("https://codeup.aliyun.com/only-org"));
  });

  it("creates GitHub Draft PR with expected endpoint, headers, and body", async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const mockFetch: typeof fetch = async (input, init) => {
      calls.push({ url: String(input), init });
      return new Response(JSON.stringify({ html_url: "https://github.com/acme/demo-repo/pull/42" }), {
        status: 201,
        headers: { "Content-Type": "application/json" },
      });
    };

    const url = await createGitHubDraftPr(
      {
        repoUrl: "https://github.com/acme/demo-repo.git",
        head: "ai/test-branch",
        base: "main",
        title: "AI fix",
        body: "details",
        token: "ghp_test",
      },
      mockFetch,
    );

    assert.equal(url, "https://github.com/acme/demo-repo/pull/42");
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, "https://api.github.com/repos/acme/demo-repo/pulls");
    assert.equal(calls[0].init?.method, "POST");
    const headers = calls[0].init?.headers as Record<string, string>;
    assert.equal(headers.Authorization, "Bearer ghp_test");
    const body = JSON.parse(String(calls[0].init?.body));
    assert.deepEqual(body, {
      title: "AI fix",
      head: "ai/test-branch",
      base: "main",
      body: "details",
      draft: true,
    });
  });

  it("creates Codeup WIP MR for center edition (queries org repository id first)", async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const mockFetch: typeof fetch = async (input, init) => {
      calls.push({ url: String(input), init });
      if (calls.length === 1) {
        return new Response(JSON.stringify({ id: 2813489 }), { status: 200 });
      }
      return new Response(JSON.stringify({ webUrl: "https://codeup.aliyun.com/org/g/r/change/7" }), {
        status: 200,
      });
    };

    const url = await createCodeupWipMr(
      {
        repoUrl: "https://codeup.aliyun.com/my-org/backend/hepai.git",
        sourceBranch: "ai/fix-mr",
        targetBranch: "main",
        title: "Fix MR bug",
        description: "desc",
        yunxiao: {
          edition: "center",
          baseUrl: "https://openapi-rdc.aliyuncs.com",
          organizationId: "org-123",
          token: "pt-yunxiao-secret",
        },
      },
      mockFetch,
    );

    assert.equal(url, "https://codeup.aliyun.com/org/g/r/change/7");
    assert.equal(calls.length, 2);
    assert.equal(
      calls[0].url,
      "https://openapi-rdc.aliyuncs.com/oapi/v1/codeup/organizations/org-123/repositories/my-org%2Fbackend%2Fhepai",
    );
    assert.equal((calls[0].init?.headers as Record<string, string>)["x-yunxiao-token"], "pt-yunxiao-secret");
    assert.equal(
      calls[1].url,
      "https://openapi-rdc.aliyuncs.com/oapi/v1/codeup/organizations/org-123/repositories/2813489/changeRequests",
    );
    assert.deepEqual(JSON.parse(String(calls[1].init?.body)), {
      title: "[WIP] Fix MR bug",
      description: "desc",
      sourceBranch: "ai/fix-mr",
      sourceProjectId: 2813489,
      targetBranch: "main",
      targetProjectId: 2813489,
    });
  });

  it("creates Codeup WIP MR for region edition (no organizationId segment)", async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const mockFetch: typeof fetch = async (input, init) => {
      calls.push({ url: String(input), init });
      if (calls.length === 1) {
        return new Response(JSON.stringify({ id: 99 }), { status: 200 });
      }
      return new Response(JSON.stringify({ detailUrl: "https://codeup.aliyun.com/org/r/change/12" }), {
        status: 200,
      });
    };

    const url = await createCodeupWipMr(
      {
        repoUrl: "https://codeup.aliyun.com/org/repo.git",
        sourceBranch: "ai/region-test",
        targetBranch: "master",
        title: "[WIP] Already prefixed",
        description: "desc",
        yunxiao: {
          edition: "region",
          baseUrl: "https://region.example.com/",
          token: "pt-region",
        },
      },
      mockFetch,
    );

    assert.equal(url, "https://codeup.aliyun.com/org/r/change/12");
    assert.equal(calls[0].url, "https://region.example.com/oapi/v1/codeup/repositories/org%2Frepo");
    assert.equal(calls[1].url, "https://region.example.com/oapi/v1/codeup/repositories/99/changeRequests");
    assert.equal(JSON.parse(String(calls[1].init?.body)).title, "[WIP] Already prefixed");
  });
});

describe("HTTP API, auth, guardrails, and execution pipeline", () => {
  it("enforces X-Runner-Token auth and fails closed when PI_RUNNER_TOKEN is empty", async () => {
    const noTokenInst = createRunnerServer({ token: "", piVersion: "1.11.0-test" });
    await listen(noTokenInst.server);
    try {
      const health = await httpCall(noTokenInst.server, "GET", "/healthz");
      assert.equal(health.status, 200);
      assert.deepEqual(health.json, {
        ok: true,
        service: "pi-runner",
        piVersion: "1.11.0-test",
        activeRuns: 0,
        maxConcurrent: 1,
      });

      const denied = await httpCall(noTokenInst.server, "POST", "/v1/runs", {
        body: validRunBody(),
        headers: { "X-Runner-Token": "anything" },
      });
      assert.equal(denied.status, 503);
    } finally {
      await close(noTokenInst.server);
    }

    const authInst = createRunnerServer({ token: TEST_TOKEN, piVersion: "1.11.0-test" });
    await listen(authInst.server);
    try {
      const missing = await httpCall(authInst.server, "GET", "/v1/runs/none");
      assert.equal(missing.status, 401);
      const wrong = await httpCall(authInst.server, "GET", "/v1/runs/none", {
        headers: { "X-Runner-Token": "wrong-token" },
      });
      assert.equal(wrong.status, 401);
      const ok = await httpCall(authInst.server, "GET", "/v1/runs/none", {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(ok.status, 404);
    } finally {
      await close(authInst.server);
    }
  });

  it("enforces disk guardrail (507) when available disk is below minimum", async () => {
    const root = makeTempDir("pi-runner-disk-");
    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot: root,
      minFreeDiskGib: 30,
      statfsImpl: async () => ({ bavail: 10, bsize: 1024 * 1024 * 1024 }), // 10 GiB
    });
    await listen(inst.server);
    try {
      const res = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody(),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(res.status, 507);
    } finally {
      await close(inst.server);
    }
  });

  it("runs full pipeline end-to-end: chmod 600 models.json, redacted logs, push, Draft PR, idempotency, cleanup", async () => {
    const root = makeTempDir("pi-runner-e2e-");
    const workRoot = join(root, "runs");
    const stateFile = join(root, "state", "runs.json");
    const { bareRepo } = createTempBareAndWorkingGitRepo(root);
    const repoUrl = "https://github.com/acme/demo-repo.git";
    const gitBin = createGitWrapperScript(root, repoUrl, bareRepo);

    let capturedModelsMode = -1;
    let sawLeakedEnv = false;
    const markerFile = join(root, "pi-probe.json");

    const piBin = createFakePiScript(
      root,
      [
        `node -e 'const fs=require("fs"); const p=process.env.PI_CODING_AGENT_DIR+"/models.json"; const mode=fs.statSync(p).mode & 0o777; const gitCfg=fs.readFileSync(".git/config","utf8"); fs.writeFileSync(${JSON.stringify(markerFile)}, JSON.stringify({mode, hasRunnerTok: !!process.env.PI_RUNNER_TOKEN, hasGitTok: !!process.env.PI_GIT_TOKEN, gitCfgHasTok: gitCfg.includes("ghp_secretTokenValue1234567890abcdef")}));'`,
        'echo "debug apiKey=sk-live-secret-1234567890 token=ghp_secretTokenValue1234567890abcdef"',
        'echo "export const added = 1;" > src/added.ts',
      ].join("\n"),
    );

    const mockFetch: typeof fetch = async () =>
      new Response(JSON.stringify({ html_url: "https://github.com/acme/demo-repo/pull/101" }), {
        status: 201,
      });

    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot,
      stateFile,
      minFreeDiskGib: 0,
      gitBin,
      piBin,
      fetchImpl: mockFetch,
    });
    await listen(inst.server);
    try {
      const startRes = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({
          runId: "e2e-1",
          workDir: "src",
          testCommand: "node -e 'process.exit(0)'",
        }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(startRes.status, 202);
      const { runnerRunId } = startRes.json;
      assert.ok(runnerRunId);
      assert.equal(startRes.json.workBranch, "ai/add-health-metric");

      // Idempotency while running or finished
      const dupWhileRunning = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "e2e-1" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(dupWhileRunning.json.runnerRunId, runnerRunId);

      await inst.runner.waitFor(runnerRunId);
      await inst.store.flush();

      const getRes = await httpCall(inst.server, "GET", `/v1/runs/${runnerRunId}`, {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(getRes.status, 200);
      assert.equal(getRes.json.status, "succeeded");
      assert.equal(getRes.json.mrUrl, "https://github.com/acme/demo-repo/pull/101");
      assert.ok(getRes.json.commitSha);
      assert.equal(getRes.json.logsTail.includes("sk-live-secret-1234567890"), false);
      assert.equal(getRes.json.logsTail.includes("ghp_secretTokenValue1234567890abcdef"), false);
      assert.match(getRes.json.testSummary, /exit=0/);

      // Check models.json permissions, env isolation, and clean .git/config
      const probe = JSON.parse(readFileSync(markerFile, "utf8"));
      capturedModelsMode = probe.mode;
      sawLeakedEnv = probe.hasRunnerTok || probe.hasGitTok;
      assert.equal(capturedModelsMode, 0o600);
      assert.equal(sawLeakedEnv, false);
      assert.equal(probe.gitCfgHasTok, false);

      // Verify push reached bare repo
      const refs = execFileSync("git", ["show-ref", "--heads"], { cwd: bareRepo, encoding: "utf8" });
      assert.match(refs, /refs\/heads\/ai\/add-health-metric/);

      // Verify temp workspace cleaned up unconditionally
      assert.equal(existsSync(join(workRoot, runnerRunId)), false);

      // Verify sanitized state file persisted with 0600
      assert.equal(existsSync(stateFile), true);
      assert.equal(statSync(stateFile).mode & 0o777, 0o600);
      const stateRaw = readFileSync(stateFile, "utf8");
      assert.equal(stateRaw.includes("sk-live-secret-1234567890"), false);
      assert.equal(stateRaw.includes("ghp_secretTokenValue1234567890abcdef"), false);

      // Idempotency after finished -> returns 200 with same runnerRunId
      const dupAfter = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "e2e-1" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(dupAfter.status, 200);
      assert.equal(dupAfter.json.runnerRunId, runnerRunId);
      assert.equal(dupAfter.json.status, "succeeded");
    } finally {
      await close(inst.server);
    }
  });

  it("rejects commit and push when changes escape workDir", async () => {
    const root = makeTempDir("pi-runner-scope-");
    const workRoot = join(root, "runs");
    const { bareRepo } = createTempBareAndWorkingGitRepo(root);
    const repoUrl = "https://github.com/acme/demo-repo.git";
    const gitBin = createGitWrapperScript(root, repoUrl, bareRepo);

    const piBin = createFakePiScript(
      root,
      [
        'echo "ok" > src/inside.ts',
        'echo "oops" > README.md',
      ].join("\n"),
    );

    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot,
      minFreeDiskGib: 0,
      gitBin,
      piBin,
    });
    await listen(inst.server);
    try {
      const startRes = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "scope-1", workDir: "src", workBranch: "ai/scope-test" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(startRes.status, 202);
      const { runnerRunId } = startRes.json;
      await inst.runner.waitFor(runnerRunId);

      const getRes = await httpCall(inst.server, "GET", `/v1/runs/${runnerRunId}`, {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(getRes.json.status, "failed");
      assert.match(getRes.json.errorMessage, /越界/);
      assert.equal(getRes.json.commitSha, null);

      const refs = execFileSync("git", ["show-ref", "--heads"], { cwd: bareRepo, encoding: "utf8" });
      assert.equal(refs.includes("ai/scope-test"), false);
      assert.equal(existsSync(join(workRoot, runnerRunId)), false);
    } finally {
      await close(inst.server);
    }
  });

  it("enforces MAX_CONCURRENT (429) and cancels running process group cleanly", async () => {
    const root = makeTempDir("pi-runner-cancel-");
    const workRoot = join(root, "runs");
    const { bareRepo } = createTempBareAndWorkingGitRepo(root);
    const repoUrl = "https://github.com/acme/demo-repo.git";
    const gitBin = createGitWrapperScript(root, repoUrl, bareRepo);

    const childPidFile = join(root, "grandchild.pid");
    const piBin = createFakePiScript(
      root,
      [
        `sleep 60 &`,
        `echo $! > "${childPidFile}"`,
        "wait",
      ].join("\n"),
    );

    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot,
      minFreeDiskGib: 0,
      maxConcurrent: 1,
      killGraceMs: 200,
      gitBin,
      piBin,
    });
    await listen(inst.server);
    try {
      const first = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "cancel-1", workBranch: "ai/cancel-me" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(first.status, 202);
      const { runnerRunId } = first.json;

      // Second distinct runId hits MAX_CONCURRENT -> 429
      const second = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "cancel-2", workBranch: "ai/other" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(second.status, 429);

      // Wait until grandchild sleep process has started
      for (let i = 0; i < 40 && !existsSync(childPidFile); i += 1) {
        await new Promise((r) => setTimeout(r, 50));
      }
      assert.equal(existsSync(childPidFile), true, "expected grandchild process pid file");
      const grandchildPid = Number(readFileSync(childPidFile, "utf8").trim());

      const delRes = await httpCall(inst.server, "DELETE", `/v1/runs/${runnerRunId}`, {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(delRes.status, 200);
      assert.deepEqual(delRes.json, { runnerRunId, status: "cancelled" });

      // Ensure grandchild in process group was killed
      let stillAlive = true;
      try {
        process.kill(grandchildPid, 0);
      } catch {
        stillAlive = false;
      }
      assert.equal(stillAlive, false, "expected grandchild in process group to be terminated");
      assert.equal(existsSync(join(workRoot, runnerRunId)), false);
    } finally {
      await close(inst.server);
    }
  });

  it("blocks push when testCommand fails while preserving diffSummary and testSummary", async () => {
    const root = makeTempDir("pi-runner-testfail-");
    const workRoot = join(root, "runs");
    const { bareRepo } = createTempBareAndWorkingGitRepo(root);
    const repoUrl = "https://github.com/acme/demo-repo.git";
    const gitBin = createGitWrapperScript(root, repoUrl, bareRepo);

    const piBin = createFakePiScript(root, 'echo "export const broken = 1;" > src/broken.ts');

    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot,
      minFreeDiskGib: 0,
      gitBin,
      piBin,
    });
    await listen(inst.server);
    try {
      const startRes = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({
          runId: "testfail-1",
          workBranch: "ai/test-fail",
          testCommand: "echo 'unit test boom'; exit 2",
        }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(startRes.status, 202);
      const { runnerRunId } = startRes.json;
      await inst.runner.waitFor(runnerRunId);

      const getRes = await httpCall(inst.server, "GET", `/v1/runs/${runnerRunId}`, {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(getRes.json.status, "failed");
      assert.match(getRes.json.errorMessage, /测试命令失败/);
      assert.match(getRes.json.diffSummary, /src\/broken\.ts/);
      assert.match(getRes.json.testSummary, /exit=2/);
      assert.match(getRes.json.testSummary, /unit test boom/);
      assert.equal(getRes.json.commitSha, null);

      const refs = execFileSync("git", ["show-ref", "--heads"], { cwd: bareRepo, encoding: "utf8" });
      assert.equal(refs.includes("ai/test-fail"), false);
      assert.equal(existsSync(join(workRoot, runnerRunId)), false);
    } finally {
      await close(inst.server);
    }
  });

  it("fails when pi produces no file changes and recovers stale running records on load", async () => {
    const root = makeTempDir("pi-runner-noop-");
    const workRoot = join(root, "runs");
    const stateFile = join(root, "state", "runs.json");
    const { bareRepo } = createTempBareAndWorkingGitRepo(root);
    const repoUrl = "https://github.com/acme/demo-repo.git";
    const gitBin = createGitWrapperScript(root, repoUrl, bareRepo);
    const piBin = createFakePiScript(root, 'echo "no changes made"');

    const inst = createRunnerServer({
      token: TEST_TOKEN,
      workRoot,
      stateFile,
      minFreeDiskGib: 0,
      gitBin,
      piBin,
    });
    await listen(inst.server);
    try {
      const startRes = await httpCall(inst.server, "POST", "/v1/runs", {
        body: validRunBody({ runId: "noop-1", workBranch: "ai/noop" }),
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      const { runnerRunId } = startRes.json;
      await inst.runner.waitFor(runnerRunId);
      const getRes = await httpCall(inst.server, "GET", `/v1/runs/${runnerRunId}`, {
        headers: { "X-Runner-Token": TEST_TOKEN },
      });
      assert.equal(getRes.json.status, "failed");
      assert.match(getRes.json.errorMessage, /未产生代码变更/);
    } finally {
      await close(inst.server);
    }

    // Write a stale running record and verify store.load() converts it to failed
    const staleFile = join(root, "stale-runs.json");
    writeFileSync(
      staleFile,
      JSON.stringify([
        {
          runnerRunId: "stale-id-1",
          runId: "stale-run-1",
          status: "running",
          workBranch: "ai/stale",
          baseBranch: "main",
          commitSha: null,
          mrUrl: null,
          diffSummary: "",
          testSummary: "",
          logsTail: "Authorization: Bearer abc123",
          errorMessage: null,
          durationMs: 100,
          startedAt: "2026-12-30T00:00:00.000Z",
          finishedAt: null,
        },
      ]),
      "utf8",
    );
    const restarted = createRunnerServer({ token: TEST_TOKEN, stateFile: staleFile });
    await restarted.store.load();
    const recovered = restarted.store.getById("stale-id-1");
    assert.ok(recovered);
    assert.equal(recovered.status, "failed");
    assert.match(recovered.errorMessage ?? "", /服务重启/);
    assert.equal(recovered.logsTail.includes("abc123"), false);
  });
});
