import { buildLoginRedirectUrl, clearStoredAuth } from '@/utils/authSession';

export type FactVisibility = 'PROJECT' | 'OWNER' | 'PRIVATE_COMPANY';

export type FactSourceType =
  | 'EMAIL'
  | 'KEY_MATTER'
  | 'WORKITEM'
  | 'MEETING'
  | 'FILE_UPLOAD'
  | 'NOTE'
  | 'CHAT_EXPORT'
  | 'ARTIFACT';

export interface ProjectSpaceItem {
  id: number;
  name: string;
  code?: string | null;
  status?: number | null;
  managerId?: number | null;
  managerName?: string | null;
  description?: string | null;
  canRead: boolean;
  canWrite: boolean;
  isProjectManager: boolean;
  canManageRepos: boolean;
  factCount: number;
  factCount7d: number;
  fileCount: number;
  repoCount: number;
  artifactInReviewCount: number;
  activeRunCount: number;
}

export interface ProjectSpaceFact {
  id: number;
  projectId: number;
  sourceType: string;
  sourceRef?: string | null;
  actorId?: number | null;
  happenedAt?: string | null;
  title?: string | null;
  body?: string | null;
  digest?: string | null;
  visibility?: FactVisibility | string | null;
  effectiveVisibility?: FactVisibility | string | null;
  fileId?: number | null;
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface FactPageResult {
  list: ProjectSpaceFact[];
  total: number;
  page: number;
  pageSize: number;
}

export interface ContextPreviewFact {
  id: number;
  sourceType?: string | null;
  title?: string | null;
  bodyPreview?: string | null;
  occurredAt?: string | null;
  createdAt?: string | null;
}

export interface ContextPreviewFile {
  id: number;
  fileName?: string | null;
  fileSize?: number | null;
  mimeType?: string | null;
  createdAt?: string | null;
}

export interface ContextPreviewResult {
  maxChars: number;
  usedChars: number;
  includedFacts: ContextPreviewFact[];
  includedFiles: ContextPreviewFile[];
  blockedFactCount: number;
  blockedFileCount: number;
  summary: string;
}

export interface SyncProjectResult {
  projectId: number;
  changedCount: number;
  syncedAt: string;
}

export interface SpaceMemberItem {
  id: number;
  projectId: number;
  userId: number;
  username?: string | null;
  realName?: string | null;
  role?: string | null;
  joinedAt?: string | null;
}

export interface SpaceFactsSummary {
  bySource: Record<string, number>;
  total: number;
  lowQuality: number;
  last24h: number;
  ungrouped?: number | null;
  ungroupedFiles: number;
  isolated?: number | null;
  thisWeekZero: boolean;
  truncated: boolean;
}

export interface SpaceAiRunItem {
  id: number;
  runNo?: string | null;
  kind?: string | null;
  sopCode?: string | null;
  status?: string | null;
  bizDate?: string | null;
  summary?: string | null;
  createdAt?: string | null;
}

export interface SpaceArtifactItem {
  id: number;
  projectId: number;
  kind?: string | null;
  title?: string | null;
  status?: string | null;
  branch?: string | null;
  mrUrl?: string | null;
  createdAt?: string | null;
}

export interface SpaceOverviewResult {
  project: ProjectSpaceItem;
  members: SpaceMemberItem[];
  summary: SpaceFactsSummary;
  recentRuns: SpaceAiRunItem[];
  pendingArtifacts: SpaceArtifactItem[];
  latestFacts: ProjectSpaceFact[];
}

export interface SpaceFileItem {
  id: number;
  filename: string;
  contentType?: string | null;
  sizeBytes?: number | null;
  source?: string | null;
  sourceRef?: string | null;
  ownerUserId?: number | null;
  createdAt?: string | null;
}

export interface SpaceGitRepoItem {
  id: number;
  projectId: number;
  name: string;
  repoUrl: string;
  defaultBranch?: string | null;
  workDir?: string | null;
  agent?: string | null;
  credentialRef?: string | null;
  testCommand?: string | null;
  loopforgeProjectId?: string | null;
  loopforgeRepositoryId?: string | null;
  loopforgeWorkflowId?: string | null;
  enabled?: number | null;
  updatedAt?: string | null;
}

export interface SaveGitRepoPayload {
  id?: number;
  name?: string;
  repoUrl: string;
  defaultBranch?: string;
  workDir?: string;
  agent?: string;
  credentialRef?: string;
  testCommand?: string | null;
  enabled?: boolean;
  loopforgeProjectId?: string | null;
  loopforgeRepositoryId?: string | null;
  loopforgeWorkflowId?: string | null;
}

export class ProjectSpaceApiError extends Error {
  status: number;
  code?: number;

  constructor(message: string, status: number, code?: number) {
    super(message);
    this.name = 'ProjectSpaceApiError';
    this.status = status;
    this.code = code;
  }
}

interface ApiEnvelope<T> {
  code: number;
  message?: string;
  data: T;
}

function isEnvelope<T>(payload: unknown): payload is ApiEnvelope<T> {
  return (
    typeof payload === 'object' &&
    payload !== null &&
    'code' in payload &&
    typeof (payload as { code: unknown }).code === 'number' &&
    'data' in payload
  );
}

function extractMessage(payload: unknown): string | undefined {
  if (typeof payload === 'object' && payload !== null && 'message' in payload) {
    const msg = (payload as { message?: unknown }).message;
    if (typeof msg === 'string' && msg.trim()) return msg.trim();
  }
  return undefined;
}

function clearAuthAndRedirect() {
  clearStoredAuth();
  if (
    typeof window !== 'undefined' &&
    !window.location.pathname.startsWith('/user/login') &&
    !window.location.pathname.startsWith('/login')
  ) {
    window.location.href = buildLoginRedirectUrl(
      window.location.pathname,
      window.location.search,
    );
  }
}

async function spaceRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers);
  if (
    !headers.has('Content-Type') &&
    init?.body &&
    !(init.body instanceof FormData)
  ) {
    headers.set('Content-Type', 'application/json');
  }
  const token =
    typeof localStorage !== 'undefined' ? localStorage.getItem('token') : null;
  if (token) headers.set('Authorization', `Bearer ${token}`);

  const response = await fetch(path, { ...init, headers }).catch((error) => {
    if (init?.signal?.aborted) throw error;
    throw new ProjectSpaceApiError('网络异常，请稍后重试', 0);
  });

  const text = await response.text();
  if (init?.signal?.aborted) {
    throw new DOMException('Aborted', 'AbortError');
  }

  let payload: unknown;
  try {
    payload = text ? JSON.parse(text) : undefined;
  } catch {
    payload = text;
  }

  if (!response.ok) {
    if (response.status === 401) clearAuthAndRedirect();
    throw new ProjectSpaceApiError(
      extractMessage(payload) ||
        (response.status === 403
          ? '无权访问该项目空间'
          : `请求失败（${response.status}）`),
      response.status,
    );
  }

  if (isEnvelope<T>(payload)) {
    if (payload.code !== 200) {
      if (payload.code === 401) clearAuthAndRedirect();
      throw new ProjectSpaceApiError(
        payload.message || '请求失败',
        response.status,
        payload.code,
      );
    }
    return payload.data;
  }

  return payload as T;
}

export const projectSpaceApi = {
  listProjects(signal?: AbortSignal): Promise<ProjectSpaceItem[]> {
    return spaceRequest<ProjectSpaceItem[]>('/api/project-space/projects', {
      signal,
    });
  },

  getOverview(
    projectId: number,
    signal?: AbortSignal,
  ): Promise<SpaceOverviewResult> {
    return spaceRequest<SpaceOverviewResult>(
      `/api/project-space/projects/${projectId}/overview`,
      { signal },
    );
  },

  listFacts(
    projectId: number,
    params: {
      types?: string;
      q?: string;
      visibility?: string;
      page?: number;
      pageSize?: number;
    },
    signal?: AbortSignal,
  ): Promise<FactPageResult> {
    const query = new URLSearchParams();
    if (params.types) query.set('types', params.types);
    if (params.q) query.set('q', params.q);
    if (params.visibility) query.set('visibility', params.visibility);
    if (params.page) query.set('page', String(params.page));
    if (params.pageSize) query.set('pageSize', String(params.pageSize));
    const qs = query.toString();
    return spaceRequest<FactPageResult>(
      `/api/project-space/projects/${projectId}/facts${qs ? `?${qs}` : ''}`,
      { signal },
    );
  },

  updateFactVisibility(
    projectId: number,
    factId: number,
    visibility: FactVisibility,
  ): Promise<ProjectSpaceFact> {
    return spaceRequest<ProjectSpaceFact>(
      `/api/project-space/projects/${projectId}/facts/${factId}/visibility`,
      {
        method: 'PATCH',
        body: JSON.stringify({ visibility }),
      },
    );
  },

  getContextPreview(
    projectId: number,
    signal?: AbortSignal,
  ): Promise<ContextPreviewResult> {
    return spaceRequest<ContextPreviewResult>(
      `/api/project-space/projects/${projectId}/context-preview`,
      { signal },
    );
  },

  syncProject(projectId: number): Promise<SyncProjectResult> {
    return spaceRequest<SyncProjectResult>(
      `/api/project-space/projects/${projectId}/sync`,
      { method: 'POST' },
    );
  },

  addNoteFact(
    projectId: number,
    payload: { title: string; body: string; visibility: FactVisibility },
  ): Promise<ProjectSpaceFact> {
    return spaceRequest<ProjectSpaceFact>(
      `/api/projects/${projectId}/facts/notes`,
      {
        method: 'POST',
        body: JSON.stringify(payload),
      },
    );
  },

  uploadFactFile(
    projectId: number,
    file: File,
    note?: string,
    visibility: FactVisibility = 'PROJECT',
  ): Promise<unknown> {
    const formData = new FormData();
    formData.append('file', file);
    if (note?.trim()) formData.append('note', note.trim());
    formData.append('visibility', visibility);
    return spaceRequest<unknown>(`/api/projects/${projectId}/facts/files`, {
      method: 'POST',
      body: formData,
    });
  },

  listFiles(
    projectId: number,
    limit = 50,
    signal?: AbortSignal,
  ): Promise<SpaceFileItem[]> {
    return spaceRequest<SpaceFileItem[]>(
      `/api/ai-files?projectId=${projectId}&limit=${limit}`,
      { signal },
    );
  },

  uploadSpaceFile(projectId: number, file: File): Promise<unknown> {
    const formData = new FormData();
    formData.append('projectId', String(projectId));
    formData.append('file', file);
    return spaceRequest<unknown>('/api/ai-files', {
      method: 'POST',
      body: formData,
    });
  },

  async downloadFile(fileId: number, fileName: string): Promise<void> {
    const headers = new Headers();
    const token =
      typeof localStorage !== 'undefined'
        ? localStorage.getItem('token')
        : null;
    if (token) headers.set('Authorization', `Bearer ${token}`);
    const response = await fetch(`/api/ai-files/${fileId}/content`, {
      headers,
    });
    if (!response.ok) {
      if (response.status === 401) clearAuthAndRedirect();
      let errMsg: string | undefined;
      try {
        const text = await response.text();
        errMsg = text ? extractMessage(JSON.parse(text)) : undefined;
      } catch {
        // 忽略非 JSON 错误体
      }
      throw new ProjectSpaceApiError(
        errMsg ||
          (response.status === 403 ? '无权下载该文件' : '文件下载失败'),
        response.status,
      );
    }
    const blob = await response.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = fileName || `file-${fileId}`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  },

  listGitRepos(
    projectId: number,
    signal?: AbortSignal,
  ): Promise<SpaceGitRepoItem[]> {
    return spaceRequest<SpaceGitRepoItem[]>(
      `/api/projects/${projectId}/git-repos`,
      { signal },
    );
  },

  saveGitRepo(
    projectId: number,
    payload: SaveGitRepoPayload,
  ): Promise<SpaceGitRepoItem> {
    return spaceRequest<SpaceGitRepoItem>(
      `/api/projects/${projectId}/git-repos`,
      {
        method: 'POST',
        body: JSON.stringify(payload),
      },
    );
  },

  deleteGitRepo(projectId: number, repoId: number): Promise<void> {
    return spaceRequest<void>(
      `/api/projects/${projectId}/git-repos/${repoId}`,
      { method: 'DELETE' },
    );
  },
};
