import { timingSafeEqual } from "node:crypto";

export const DEFAULT_BASE_BRANCH = "main";
export const DEFAULT_TIMEOUT_SECONDS = 900;
export const MIN_TIMEOUT_SECONDS = 60;
export const MAX_TIMEOUT_SECONDS = 3600;
export const LOGS_TAIL_MAX_CHARS = 8000;
export const SUMMARY_MAX_CHARS = 4000;

export const WORK_BRANCH_REGEX = /^ai\/[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$/;
export const DEFAULT_YUNXIAO_BASE_URL = "https://openapi-rdc.aliyuncs.com";

const CONTROL_CHAR_REGEX = /[\u0000-\u001f\u007f]/;
const INVALID_GIT_REF_CHARS_REGEX = /[\s~^:?*[\\]/;
const SAFE_API_ID_REGEX = /^[a-z0-9][a-z0-9-]{0,63}$/;
const SAFE_PROVIDER_REGEX = /^[A-Za-z0-9][A-Za-z0-9._/-]{0,63}$/;

export type GitPlatformChoice = "auto" | "github" | "yunxiao";
export type YunxiaoEdition = "center" | "region";

export interface ModelConfig {
  provider: string;
  id: string;
  baseUrl: string;
  apiKey: string;
  proxy?: string;
  api?: string;
}

export interface GitAuthConfig {
  token: string;
  username?: string;
}

export interface YunxiaoConfig {
  edition: YunxiaoEdition;
  baseUrl: string;
  organizationId?: string;
  token?: string;
}

export interface RunRequest {
  runId: string;
  title: string;
  repoUrl: string;
  baseBranch: string;
  workBranch: string;
  prompt: string;
  systemPrompt?: string;
  workDir?: string;
  testCommand?: string;
  timeoutSeconds: number;
  model: ModelConfig;
  gitPlatform: GitPlatformChoice;
  gitAuth?: GitAuthConfig;
  yunxiao?: YunxiaoConfig;
}

export type ValidationResult<T> = { ok: true; value: T } | { ok: false; message: string };

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function tokensMatch(supplied: string | string[] | undefined, expected: string): boolean {
  if (!expected || typeof supplied !== "string") return false;
  const a = Buffer.from(supplied, "utf8");
  const b = Buffer.from(expected, "utf8");
  if (a.length !== b.length) return false;
  return timingSafeEqual(a, b);
}

export function hasControlChars(value: string): boolean {
  return CONTROL_CHAR_REGEX.test(value);
}

export function validateRepoUrl(raw: string): string | null {
  if (!raw || typeof raw !== "string") {
    return "repoUrl is required";
  }
  if (hasControlChars(raw) || /\s/.test(raw)) {
    return "repoUrl must not contain control characters or whitespace";
  }
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    return "repoUrl must be a valid https URL";
  }
  if (parsed.protocol !== "https:") {
    return "repoUrl must use https:// protocol";
  }
  if (parsed.username || parsed.password) {
    return "repoUrl must not embed credentials";
  }
  if (parsed.search || parsed.hash) {
    return "repoUrl must not contain query parameters or fragments";
  }
  if (!parsed.hostname || !parsed.pathname || parsed.pathname === "/") {
    return "repoUrl must include host and repository path";
  }
  return null;
}

export function validateHttpUrl(raw: string, fieldName: string): string | null {
  if (!raw || typeof raw !== "string") {
    return `${fieldName} is required`;
  }
  if (hasControlChars(raw) || /\s/.test(raw)) {
    return `${fieldName} must not contain control characters or whitespace`;
  }
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    return `${fieldName} must be a valid http(s) URL`;
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    return `${fieldName} must use http or https protocol`;
  }
  if (parsed.username || parsed.password) {
    return `${fieldName} must not embed credentials`;
  }
  return null;
}

export function validateBaseBranch(raw: string): string | null {
  if (!raw || typeof raw !== "string") {
    return "baseBranch must be a non-empty string";
  }
  if (raw.length > 200) {
    return "baseBranch is too long";
  }
  if (hasControlChars(raw) || INVALID_GIT_REF_CHARS_REGEX.test(raw)) {
    return "baseBranch contains invalid git ref characters";
  }
  if (raw.startsWith("-") || raw.startsWith("/") || raw.endsWith("/") || raw.endsWith(".")) {
    return "baseBranch is not a valid git ref";
  }
  if (raw.includes("..") || raw.includes("//") || raw.includes("/.") || raw.includes("@{")) {
    return "baseBranch contains forbidden git ref sequence";
  }
  if (raw.split("/").some((segment) => segment.length === 0 || segment.endsWith(".lock"))) {
    return "baseBranch contains invalid ref segment";
  }
  return null;
}

export function validateWorkBranch(raw: string): string | null {
  if (!raw || typeof raw !== "string") {
    return "workBranch is required";
  }
  if (hasControlChars(raw) || /\s/.test(raw)) {
    return "workBranch must not contain control characters or whitespace";
  }
  if (raw === "main" || raw === "master" || raw.startsWith("release/")) {
    return "workBranch must not target protected branches";
  }
  if (!WORK_BRANCH_REGEX.test(raw)) {
    return "workBranch must match ^ai/[A-Za-z0-9][A-Za-z0-9._/-]{0,100}$";
  }
  if (raw.includes("..") || raw.includes("//") || raw.includes("/.")) {
    return "workBranch contains forbidden sequence (.., //, or /.)";
  }
  if (raw.endsWith("/") || raw.endsWith(".")) {
    return "workBranch must not end with '/' or '.'";
  }
  if (raw.split("/").some((segment) => segment.length === 0 || segment.endsWith(".lock"))) {
    return "workBranch must not contain empty or .lock segments";
  }
  return null;
}

export function validateWorkDir(raw: string | undefined): ValidationResult<string | undefined> {
  if (raw === undefined) {
    return { ok: true, value: undefined };
  }
  if (typeof raw !== "string") {
    return { ok: false, message: "workDir must be a string" };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: true, value: undefined };
  }
  if (hasControlChars(trimmed)) {
    return { ok: false, message: "workDir must not contain control characters" };
  }
  if (trimmed.includes("\\")) {
    return { ok: false, message: "workDir must use forward slashes" };
  }
  if (trimmed.startsWith("/") || /^[A-Za-z]:/.test(trimmed)) {
    return { ok: false, message: "workDir must be a relative path" };
  }
  const segments = trimmed.split("/");
  const normalized: string[] = [];
  for (const segment of segments) {
    if (!segment || segment === ".") continue;
    if (segment === "..") {
      return { ok: false, message: "workDir must not contain '..' segments" };
    }
    if (segment === ".git") {
      return { ok: false, message: "workDir must not target .git" };
    }
    normalized.push(segment);
  }
  if (normalized.length === 0) {
    return { ok: true, value: undefined };
  }
  return { ok: true, value: normalized.join("/") };
}

export function clampTimeoutSeconds(value: unknown): ValidationResult<number> {
  if (value === undefined) {
    return { ok: true, value: DEFAULT_TIMEOUT_SECONDS };
  }
  if (typeof value !== "number" || !Number.isFinite(value)) {
    return { ok: false, message: "timeoutSeconds must be a finite number" };
  }
  const rounded = Math.floor(value);
  return { ok: true, value: Math.max(MIN_TIMEOUT_SECONDS, Math.min(MAX_TIMEOUT_SECONDS, rounded)) };
}

export function validateRunRequest(body: unknown): ValidationResult<RunRequest> {
  if (!isPlainObject(body)) {
    return { ok: false, message: "request body must be a JSON object" };
  }

  if (typeof body.runId !== "string" || body.runId.trim().length === 0) {
    return { ok: false, message: "missing or invalid field: runId" };
  }
  const runId = body.runId.trim();
  if (runId.length > 128 || hasControlChars(runId)) {
    return { ok: false, message: "runId must be <= 128 chars without control characters" };
  }

  if (typeof body.title !== "string" || body.title.trim().length === 0) {
    return { ok: false, message: "missing or invalid field: title" };
  }
  const title = body.title.trim();
  if (title.length > 200 || hasControlChars(title)) {
    return { ok: false, message: "title must be <= 200 chars without control characters" };
  }

  if (typeof body.repoUrl !== "string") {
    return { ok: false, message: "missing or invalid field: repoUrl" };
  }
  const repoUrl = body.repoUrl.trim();
  const repoErr = validateRepoUrl(repoUrl);
  if (repoErr) {
    return { ok: false, message: repoErr };
  }

  let baseBranch = DEFAULT_BASE_BRANCH;
  if (body.baseBranch !== undefined) {
    if (typeof body.baseBranch !== "string") {
      return { ok: false, message: "baseBranch must be a string" };
    }
    baseBranch = body.baseBranch.trim() || DEFAULT_BASE_BRANCH;
  }
  const baseErr = validateBaseBranch(baseBranch);
  if (baseErr) {
    return { ok: false, message: baseErr };
  }

  if (typeof body.workBranch !== "string") {
    return { ok: false, message: "missing or invalid field: workBranch" };
  }
  const workBranch = body.workBranch.trim();
  const workBranchErr = validateWorkBranch(workBranch);
  if (workBranchErr) {
    return { ok: false, message: workBranchErr };
  }

  if (typeof body.prompt !== "string" || body.prompt.trim().length === 0) {
    return { ok: false, message: "missing or invalid field: prompt" };
  }
  if (body.prompt.length > 100_000) {
    return { ok: false, message: "prompt exceeds 100000 characters" };
  }

  let systemPrompt: string | undefined;
  if (body.systemPrompt !== undefined) {
    if (typeof body.systemPrompt !== "string") {
      return { ok: false, message: "systemPrompt must be a string" };
    }
    if (body.systemPrompt.length > 50_000) {
      return { ok: false, message: "systemPrompt exceeds 50000 characters" };
    }
    systemPrompt = body.systemPrompt;
  }

  const workDirResult = validateWorkDir(body.workDir as string | undefined);
  if (!workDirResult.ok) {
    return workDirResult;
  }

  let testCommand: string | undefined;
  if (body.testCommand !== undefined) {
    if (typeof body.testCommand !== "string") {
      return { ok: false, message: "testCommand must be a string" };
    }
    const trimmed = body.testCommand.trim();
    if (trimmed.length > 2000 || trimmed.includes("\0")) {
      return { ok: false, message: "testCommand must be <= 2000 chars without NUL bytes" };
    }
    testCommand = trimmed || undefined;
  }

  const timeoutResult = clampTimeoutSeconds(body.timeoutSeconds);
  if (!timeoutResult.ok) {
    return timeoutResult;
  }

  if (!isPlainObject(body.model)) {
    return { ok: false, message: "missing or invalid field: model" };
  }
  const modelRaw = body.model;
  for (const key of ["provider", "id", "baseUrl", "apiKey"] as const) {
    if (typeof modelRaw[key] !== "string" || (modelRaw[key] as string).trim().length === 0) {
      return { ok: false, message: `missing or invalid field: model.${key}` };
    }
  }
  const provider = (modelRaw.provider as string).trim();
  const modelId = (modelRaw.id as string).trim();
  const modelBaseUrl = (modelRaw.baseUrl as string).trim();
  const apiKey = (modelRaw.apiKey as string).trim();
  if (!SAFE_PROVIDER_REGEX.test(provider) || hasControlChars(provider)) {
    return { ok: false, message: "model.provider contains invalid characters" };
  }
  if (modelId.length > 200 || hasControlChars(modelId) || /\s/.test(modelId)) {
    return { ok: false, message: "model.id contains invalid characters" };
  }
  const modelBaseErr = validateHttpUrl(modelBaseUrl, "model.baseUrl");
  if (modelBaseErr) {
    return { ok: false, message: modelBaseErr };
  }

  let proxy: string | undefined;
  if (modelRaw.proxy !== undefined) {
    if (typeof modelRaw.proxy !== "string") {
      return { ok: false, message: "model.proxy must be a string" };
    }
    const trimmed = modelRaw.proxy.trim();
    if (trimmed) {
      const proxyErr = validateHttpUrl(trimmed, "model.proxy");
      if (proxyErr) {
        return { ok: false, message: proxyErr };
      }
      proxy = trimmed;
    }
  }

  let api: string | undefined;
  if (modelRaw.api !== undefined) {
    if (typeof modelRaw.api !== "string") {
      return { ok: false, message: "model.api must be a string" };
    }
    const trimmed = modelRaw.api.trim();
    if (trimmed) {
      if (!SAFE_API_ID_REGEX.test(trimmed)) {
        return { ok: false, message: "model.api contains invalid characters" };
      }
      api = trimmed;
    }
  }

  let gitPlatform: GitPlatformChoice = "auto";
  if (body.gitPlatform !== undefined) {
    if (body.gitPlatform !== "auto" && body.gitPlatform !== "github" && body.gitPlatform !== "yunxiao") {
      return { ok: false, message: 'gitPlatform must be one of "auto", "github", "yunxiao"' };
    }
    gitPlatform = body.gitPlatform;
  }

  let gitAuth: GitAuthConfig | undefined;
  if (body.gitAuth !== undefined) {
    if (!isPlainObject(body.gitAuth)) {
      return { ok: false, message: "gitAuth must be an object" };
    }
    if (typeof body.gitAuth.token !== "string" || body.gitAuth.token.trim().length === 0) {
      return { ok: false, message: "gitAuth.token must be a non-empty string" };
    }
    const token = body.gitAuth.token.trim();
    if (hasControlChars(token)) {
      return { ok: false, message: "gitAuth.token must not contain control characters" };
    }
    let username: string | undefined;
    if (body.gitAuth.username !== undefined) {
      if (typeof body.gitAuth.username !== "string") {
        return { ok: false, message: "gitAuth.username must be a string" };
      }
      const trimmed = body.gitAuth.username.trim();
      if (trimmed) {
        if (hasControlChars(trimmed)) {
          return { ok: false, message: "gitAuth.username must not contain control characters" };
        }
        username = trimmed;
      }
    }
    gitAuth = { token, username };
  }

  let yunxiao: YunxiaoConfig | undefined;
  if (body.yunxiao !== undefined) {
    if (!isPlainObject(body.yunxiao)) {
      return { ok: false, message: "yunxiao must be an object" };
    }
    const editionRaw = body.yunxiao.edition ?? "center";
    if (editionRaw !== "center" && editionRaw !== "region") {
      return { ok: false, message: 'yunxiao.edition must be "center" or "region"' };
    }
    let yBaseUrl = DEFAULT_YUNXIAO_BASE_URL;
    if (body.yunxiao.baseUrl !== undefined) {
      if (typeof body.yunxiao.baseUrl !== "string") {
        return { ok: false, message: "yunxiao.baseUrl must be a string" };
      }
      const trimmed = body.yunxiao.baseUrl.trim();
      if (trimmed) {
        const yUrlErr = validateHttpUrl(trimmed, "yunxiao.baseUrl");
        if (yUrlErr) {
          return { ok: false, message: yUrlErr };
        }
        yBaseUrl = trimmed.replace(/\/+$/, "");
      }
    }
    let organizationId: string | undefined;
    if (body.yunxiao.organizationId !== undefined) {
      if (typeof body.yunxiao.organizationId !== "string") {
        return { ok: false, message: "yunxiao.organizationId must be a string" };
      }
      const trimmed = body.yunxiao.organizationId.trim();
      if (trimmed) {
        if (hasControlChars(trimmed) || trimmed.includes("/")) {
          return { ok: false, message: "yunxiao.organizationId contains invalid characters" };
        }
        organizationId = trimmed;
      }
    }
    let yToken: string | undefined;
    if (body.yunxiao.token !== undefined) {
      if (typeof body.yunxiao.token !== "string") {
        return { ok: false, message: "yunxiao.token must be a string" };
      }
      const trimmed = body.yunxiao.token.trim();
      if (trimmed) {
        if (hasControlChars(trimmed)) {
          return { ok: false, message: "yunxiao.token must not contain control characters" };
        }
        yToken = trimmed;
      }
    }
    yunxiao = { edition: editionRaw, baseUrl: yBaseUrl, organizationId, token: yToken };
  }

  return {
    ok: true,
    value: {
      runId,
      title,
      repoUrl,
      baseBranch,
      workBranch,
      prompt: body.prompt,
      systemPrompt,
      workDir: workDirResult.value,
      testCommand,
      timeoutSeconds: timeoutResult.value,
      model: {
        provider,
        id: modelId,
        baseUrl: modelBaseUrl,
        apiKey,
        proxy,
        api,
      },
      gitPlatform,
      gitAuth,
      yunxiao,
    },
  };
}

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

export function createRedactor(secrets: ReadonlyArray<string | undefined>): (input: string) => string {
  const uniqueSecrets = Array.from(
    new Set(
      secrets
        .filter((s): s is string => typeof s === "string" && s.length >= 4)
        .map((s) => s.trim())
        .filter((s) => s.length >= 4),
    ),
  ).sort((a, b) => b.length - a.length);

  const exactRegex =
    uniqueSecrets.length > 0 ? new RegExp(uniqueSecrets.map(escapeRegex).join("|"), "g") : null;

  return (input: string): string => {
    if (!input) return input;
    let output = input;
    if (exactRegex) {
      output = output.replace(exactRegex, "[REDACTED]");
    }
    output = output
      .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]+/gi, "$1[REDACTED]")
      .replace(/(Basic\s+)[A-Za-z0-9+/=]+/gi, "$1[REDACTED]")
      .replace(
        /((?:x-yunxiao-token|x-runner-token|private-token)\s*[:=]\s*)[^\s"',;}{]+/gi,
        "$1[REDACTED]",
      )
      .replace(
        /(authorization\s*[:=]\s*)(?:(Bearer|Basic)\s+)?([^\s"',;}{]+)/gi,
        (_match, prefix: string, scheme: string | undefined) =>
          scheme ? `${prefix}${scheme} [REDACTED]` : `${prefix}[REDACTED]`,
      )
      .replace(/(https?:\/\/)[^/\s:@]+:[^/\s@]+@/gi, "$1[REDACTED]@")
      .replace(/\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,}|pt-[A-Za-z0-9_-]{12,})\b/g, "[REDACTED]")
      .replace(
        /((?:api[_-]?key|access[_-]?token|auth[_-]?token|secret|password)\s*[:=]\s*["']?)[^\s"',;}{]+/gi,
        "$1[REDACTED]",
      );
    return output;
  };
}

export function collectSecretsFromRequest(req: RunRequest): string[] {
  return [req.model.apiKey, req.gitAuth?.token, req.yunxiao?.token].filter(
    (s): s is string => typeof s === "string" && s.length > 0,
  );
}

export function tailChars(text: string, maxChars: number = LOGS_TAIL_MAX_CHARS): string {
  if (text.length <= maxChars) return text;
  return text.slice(text.length - maxChars);
}

export function truncateChars(text: string, maxChars: number = SUMMARY_MAX_CHARS): string {
  if (text.length <= maxChars) return text;
  return `${text.slice(0, maxChars)}\n... [truncated]`;
}
