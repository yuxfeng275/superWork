import { DEFAULT_YUNXIAO_BASE_URL, type GitPlatformChoice, type YunxiaoConfig } from "./security.js";

export type ResolvedGitPlatform = "github" | "yunxiao" | null;

export interface ParsedGitHubRepo {
  owner: string;
  repo: string;
}

export interface ParsedCodeupRepo {
  pathWithNamespace: string;
}

export function detectGitPlatform(repoUrl: string, choice: GitPlatformChoice = "auto"): ResolvedGitPlatform {
  if (choice === "github" || choice === "yunxiao") {
    return choice;
  }
  let parsed: URL;
  try {
    parsed = new URL(repoUrl);
  } catch {
    return null;
  }
  const host = parsed.hostname.toLowerCase();
  if (host === "github.com") return "github";
  if (host === "codeup.aliyun.com") return "yunxiao";
  return null;
}

export function parseGitHubRepo(repoUrl: string): ParsedGitHubRepo {
  const parsed = new URL(repoUrl);
  if (parsed.protocol !== "https:" || parsed.hostname.toLowerCase() !== "github.com") {
    throw new Error(`Not a GitHub HTTPS URL: ${repoUrl}`);
  }
  const trimmedPath = parsed.pathname.replace(/^\/+/, "").replace(/\/+$/, "").replace(/\.git$/i, "");
  const parts = trimmedPath.split("/");
  if (parts.length !== 2 || !parts[0] || !parts[1] || parts.some((p) => p === "." || p === "..")) {
    throw new Error(`Cannot parse owner/repo from GitHub URL: ${repoUrl}`);
  }
  return { owner: parts[0], repo: parts[1] };
}

export function parseCodeupRepo(repoUrl: string): ParsedCodeupRepo {
  const parsed = new URL(repoUrl);
  if (parsed.protocol !== "https:" || parsed.hostname.toLowerCase() !== "codeup.aliyun.com") {
    throw new Error(`Not a Codeup HTTPS URL: ${repoUrl}`);
  }
  const trimmedPath = parsed.pathname.replace(/^\/+/, "").replace(/\/+$/, "").replace(/\.git$/i, "");
  const parts = trimmedPath.split("/");
  if (parts.length < 2 || parts.some((p) => !p || p === "." || p === "..")) {
    throw new Error(`Cannot parse repository path from Codeup URL: ${repoUrl}`);
  }
  return { pathWithNamespace: parts.join("/") };
}

export interface CreateGitHubDraftPrInput {
  repoUrl: string;
  head: string;
  base: string;
  title: string;
  body: string;
  token: string;
}

export interface CreateCodeupWipMrInput {
  repoUrl: string;
  sourceBranch: string;
  targetBranch: string;
  title: string;
  description: string;
  yunxiao?: YunxiaoConfig;
  gitToken?: string;
}

export type FetchLike = typeof fetch;

export async function createGitHubDraftPr(
  input: CreateGitHubDraftPrInput,
  fetchImpl: FetchLike = fetch,
): Promise<string> {
  const { owner, repo } = parseGitHubRepo(input.repoUrl);
  const url = `https://api.github.com/repos/${encodeURIComponent(owner)}/${encodeURIComponent(repo)}/pulls`;
  const response = await fetchImpl(url, {
    method: "POST",
    headers: {
      Accept: "application/vnd.github+json",
      Authorization: `Bearer ${input.token}`,
      "X-GitHub-Api-Version": "2022-11-28",
      "Content-Type": "application/json",
      "User-Agent": "hepai-pi-runner/0.1.0",
    },
    body: JSON.stringify({
      title: input.title,
      head: input.head,
      base: input.base,
      body: input.body,
      draft: true,
    }),
  });

  const text = await response.text();
  if (!response.ok) {
    throw new Error(`GitHub Draft PR API failed (${response.status}): ${text.slice(0, 500)}`);
  }
  let data: Record<string, unknown>;
  try {
    data = JSON.parse(text) as Record<string, unknown>;
  } catch {
    throw new Error("GitHub Draft PR API returned non-JSON response");
  }
  if (typeof data.html_url !== "string" || !data.html_url) {
    throw new Error("GitHub Draft PR API response missing html_url");
  }
  return data.html_url;
}

export function buildCodeupApiPrefix(yunxiao: YunxiaoConfig | undefined): string {
  const edition = yunxiao?.edition ?? "center";
  const baseUrl = (yunxiao?.baseUrl || DEFAULT_YUNXIAO_BASE_URL).replace(/\/+$/, "");
  if (edition === "center") {
    const orgId = yunxiao?.organizationId?.trim();
    if (!orgId) {
      throw new Error("yunxiao.organizationId is required when edition is 'center'");
    }
    return `${baseUrl}/oapi/v1/codeup/organizations/${encodeURIComponent(orgId)}`;
  }
  return `${baseUrl}/oapi/v1/codeup`;
}

export async function createCodeupWipMr(
  input: CreateCodeupWipMrInput,
  fetchImpl: FetchLike = fetch,
): Promise<string> {
  const token = input.yunxiao?.token?.trim() || input.gitToken?.trim();
  if (!token) {
    throw new Error("yunxiao.token or gitAuth.token is required to create a Codeup MR");
  }

  const { pathWithNamespace } = parseCodeupRepo(input.repoUrl);
  const prefix = buildCodeupApiPrefix(input.yunxiao);

  const repoApiUrl = `${prefix}/repositories/${encodeURIComponent(pathWithNamespace)}`;
  const repoResp = await fetchImpl(repoApiUrl, {
    method: "GET",
    headers: {
      "x-yunxiao-token": token,
      Accept: "application/json",
    },
  });
  const repoText = await repoResp.text();
  if (!repoResp.ok) {
    throw new Error(`Codeup get repository API failed (${repoResp.status}): ${repoText.slice(0, 500)}`);
  }
  let repoData: Record<string, unknown>;
  try {
    repoData = JSON.parse(repoText) as Record<string, unknown>;
  } catch {
    throw new Error("Codeup get repository API returned non-JSON response");
  }
  const projectId = repoData.id;
  if (typeof projectId !== "number" || !Number.isInteger(projectId) || projectId <= 0) {
    throw new Error("Codeup get repository API response missing integer id");
  }

  const mrTitle = input.title.startsWith("[WIP] ") ? input.title : `[WIP] ${input.title}`;
  const mrApiUrl = `${prefix}/repositories/${projectId}/changeRequests`;
  const mrResp = await fetchImpl(mrApiUrl, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "x-yunxiao-token": token,
      Accept: "application/json",
    },
    body: JSON.stringify({
      title: mrTitle,
      description: input.description,
      sourceBranch: input.sourceBranch,
      sourceProjectId: projectId,
      targetBranch: input.targetBranch,
      targetProjectId: projectId,
    }),
  });

  const mrText = await mrResp.text();
  if (!mrResp.ok) {
    throw new Error(`Codeup create changeRequest API failed (${mrResp.status}): ${mrText.slice(0, 500)}`);
  }
  let mrData: Record<string, unknown>;
  try {
    mrData = JSON.parse(mrText) as Record<string, unknown>;
  } catch {
    throw new Error("Codeup create changeRequest API returned non-JSON response");
  }
  const mrUrl =
    typeof mrData.webUrl === "string" && mrData.webUrl
      ? mrData.webUrl
      : typeof mrData.detailUrl === "string" && mrData.detailUrl
        ? mrData.detailUrl
        : null;
  if (!mrUrl) {
    throw new Error("Codeup create changeRequest API response missing webUrl/detailUrl");
  }
  return mrUrl;
}
