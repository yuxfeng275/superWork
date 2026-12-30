import { buildLoginRedirectUrl, clearStoredAuth } from '@/utils/authSession';

export type DeliveryTemplateCode =
  | 'CODE_BACKEND'
  | 'CODE_FRONTEND'
  | 'BUGFIX'
  | 'DOC_PLAN';

export type DeliveryStage =
  | 'DRAFT'
  | 'CLARIFYING'
  | 'PLANNING'
  | 'WAITING_APPROVAL'
  | 'EXECUTING'
  | 'IN_ACCEPTANCE'
  | 'CLOSED'
  | 'ABANDONED';

export interface SpecCriterion {
  id: string;
  text: string;
  checked: boolean;
}

export interface DeliverySpec {
  goal: string;
  inScope: string[];
  outScope: string[];
  criteria: SpecCriterion[];
  frozen: boolean;
}

export interface ClarifyMessage {
  id: string;
  role: 'USER' | 'ASSISTANT' | string;
  actorId?: number | null;
  actorName: string;
  content: string;
  referencedFactIds: number[];
  createdAt: string;
}

export interface PlanChangeItem {
  target: string;
  action: string;
  reason: string;
}

export interface PlanImpactItem {
  area: string;
  risk: string;
  rollback: string;
}

export interface PlanVersion {
  version: number;
  round: number;
  summary: string;
  changes: PlanChangeItem[];
  impacts: PlanImpactItem[];
  tests: string;
  factIds: number[];
  artifactId?: number | null;
  createdBy?: number | null;
  createdByName?: string | null;
  createdAt: string;
}

export interface DeliveryRound {
  round: number;
  stage: string;
  status: string;
  comment?: string | null;
  decidedBy?: number | null;
  decidedByName?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
}

export interface DocDeliverySection {
  heading: string;
  content: string;
}

export interface DocDelivery {
  mode: string;
  modeLabel: string;
  title: string;
  summary: string;
  sections: DocDeliverySection[];
  factIds: number[];
  artifactId?: number | null;
  generatedAt: string;
}

export interface AuditLogEntry {
  at: string;
  actorId?: number | null;
  actorName: string;
  action: string;
  detail: string;
}

export interface DeliveryKpiSummary {
  total: number;
  active: number;
  waitingApproval: number;
  inAcceptance: number;
  unknown: number;
  closed: number;
}

export interface DeliveryListItem {
  id: number;
  itemNo: string;
  projectId: number;
  projectName: string;
  title: string;
  description?: string | null;
  templateCode: DeliveryTemplateCode | string;
  stage: DeliveryStage | string;
  ownerUserId: number;
  ownerName: string;
  approverUserId?: number | null;
  approverName?: string | null;
  repoId?: number | null;
  repoName?: string | null;
  currentRound: number;
  boundFactCount: number;
  criteriaTotal: number;
  criteriaChecked: number;
  hasUnknown: boolean;
  writtenFactId?: number | null;
  version: number;
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface DeliveryListResult {
  list: DeliveryListItem[];
  total: number;
  page: number;
  pageSize: number;
  kpi: DeliveryKpiSummary;
}

export interface ShareableFactItem {
  id: number;
  sourceType: string;
  title?: string | null;
  digest?: string | null;
  happenedAt?: string | null;
  createdAt?: string | null;
}

export interface DeliveryRepoOption {
  id: number;
  name: string;
  repoUrl: string;
  defaultBranch?: string | null;
  enabled: boolean;
}

export interface DeliveryMemberOption {
  id: number;
  projectId: number;
  userId: number;
  username?: string | null;
  realName?: string | null;
  role?: string | null;
}

export interface RunNodeSnapshot {
  id: number;
  nodeKey: string;
  seq?: number | null;
  executorKind?: string | null;
  status: string;
  attempt?: number | null;
  errorCode?: string | null;
  errorMessage?: string | null;
  outputJson?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
}

export interface RunArtifactSnapshot {
  id: number;
  kind: string;
  title?: string | null;
  status: string;
  branch?: string | null;
  mrUrl?: string | null;
  commitSha?: string | null;
  testSummary?: string | null;
  createdAt?: string | null;
}

export interface RunSnapshot {
  runId: number;
  runNo?: string | null;
  status: string;
  summary?: string | null;
  hasUnknown: boolean;
  startedAt?: string | null;
  finishedAt?: string | null;
  nodes: RunNodeSnapshot[];
  artifacts: RunArtifactSnapshot[];
}

export interface DeliveryCapabilities {
  canWrite: boolean;
  canApprove: boolean;
  isProjectManager: boolean;
}

export interface DeliveryDetail {
  id: number;
  itemNo: string;
  projectId: number;
  projectName: string;
  title: string;
  description?: string | null;
  templateCode: DeliveryTemplateCode | string;
  stage: DeliveryStage | string;
  ownerUserId: number;
  ownerName: string;
  approverUserId?: number | null;
  approverName?: string | null;
  repoId?: number | null;
  repoName?: string | null;
  boundFactIds: number[];
  spec: DeliverySpec;
  clarifyMessages: ClarifyMessage[];
  planVersions: PlanVersion[];
  rounds: DeliveryRound[];
  currentRound: number;
  currentRunId?: number | null;
  acceptedArtifactId?: number | null;
  writtenFactId?: number | null;
  prMergedConfirmed: boolean;
  writebackTitle?: string | null;
  writebackSummary?: string | null;
  writebackVisibility?: string | null;
  docDelivery?: DocDelivery | null;
  auditLog: AuditLogEntry[];
  version: number;
  createdAt?: string | null;
  updatedAt?: string | null;
  runSnapshot?: RunSnapshot | null;
  shareableFacts: ShareableFactItem[];
  repos: DeliveryRepoOption[];
  members: DeliveryMemberOption[];
  capabilities: DeliveryCapabilities;
}

export interface ReconcileResult {
  hasUnknown: boolean;
  advancedToAcceptance: boolean;
  message: string;
  detail: DeliveryDetail;
}

export interface DeliveryProjectOption {
  id: number;
  name: string;
  code?: string | null;
  canWrite: boolean;
}

export class DeliveryApiError extends Error {
  status: number;
  code?: number;

  constructor(message: string, status: number, code?: number) {
    super(message);
    this.name = 'DeliveryApiError';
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

async function deliveryRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers);
  if (!headers.has('Content-Type') && init?.body) {
    headers.set('Content-Type', 'application/json');
  }
  const token =
    typeof localStorage !== 'undefined' ? localStorage.getItem('token') : null;
  if (token) headers.set('Authorization', `Bearer ${token}`);

  const response = await fetch(path, { ...init, headers }).catch((error) => {
    if (init?.signal?.aborted) throw error;
    throw new DeliveryApiError('网络异常，请稍后重试', 0);
  });

  const text = await response.text();
  if (init?.signal?.aborted) {
    throw new DOMException('Aborted', 'AbortError');
  }

  let payload: unknown;
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch {
      payload = undefined;
    }
  }

  if (response.status === 401) {
    clearAuthAndRedirect();
    throw new DeliveryApiError(
      extractMessage(payload) || '登录已失效，请重新登录',
      401,
    );
  }

  if (!response.ok) {
    throw new DeliveryApiError(
      extractMessage(payload) || `请求失败（${response.status}）`,
      response.status,
    );
  }

  if (isEnvelope<T>(payload)) {
    if (payload.code !== 200) {
      throw new DeliveryApiError(
        payload.message || '请求失败',
        response.status,
        payload.code,
      );
    }
    return payload.data;
  }

  return payload as T;
}

export const deliveryApi = {
  listProjects(signal?: AbortSignal) {
    return deliveryRequest<DeliveryProjectOption[]>(
      '/api/project-space/projects',
      { method: 'GET', signal },
    );
  },

  list(
    params: {
      projectId?: number;
      stage?: string;
      templateCode?: string;
      q?: string;
      page?: number;
      pageSize?: number;
    },
    signal?: AbortSignal,
  ) {
    const qs = new URLSearchParams();
    if (params.projectId) qs.set('projectId', String(params.projectId));
    if (params.stage && params.stage !== 'ALL') qs.set('stage', params.stage);
    if (params.templateCode && params.templateCode !== 'ALL') {
      qs.set('templateCode', params.templateCode);
    }
    if (params.q && params.q.trim()) qs.set('q', params.q.trim());
    if (params.page) qs.set('page', String(params.page));
    if (params.pageSize) qs.set('pageSize', String(params.pageSize));
    const query = qs.toString();
    return deliveryRequest<DeliveryListResult>(
      `/api/deliveries${query ? `?${query}` : ''}`,
      { method: 'GET', signal },
    );
  },

  create(payload: {
    projectId: number;
    title: string;
    description?: string;
    templateCode: DeliveryTemplateCode | string;
    repoId?: number | null;
    approverUserId?: number | null;
    boundFactIds?: number[];
  }) {
    return deliveryRequest<DeliveryDetail>('/api/deliveries', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  getDetail(id: number, signal?: AbortSignal) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}`, {
      method: 'GET',
      signal,
    });
  },

  patch(
    id: number,
    payload: {
      version: number;
      title?: string;
      description?: string;
      templateCode?: string;
      repoId?: number | null;
      clearRepo?: boolean;
      approverUserId?: number | null;
      clearApprover?: boolean;
      boundFactIds?: number[];
      spec?: DeliverySpec;
    },
  ) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    });
  },

  clarify(
    id: number,
    payload: { version: number; content: string; referencedFactIds?: number[] },
  ) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}/clarify`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  generatePlan(
    id: number,
    payload: { version: number; extraInstruction?: string },
  ) {
    return deliveryRequest<DeliveryDetail>(
      `/api/deliveries/${id}/generate-plan`,
      {
        method: 'POST',
        body: JSON.stringify(payload),
      },
    );
  },

  updatePlan(
    id: number,
    payload: {
      version: number;
      summary?: string;
      changes?: PlanChangeItem[];
      impacts?: PlanImpactItem[];
      tests?: string;
    },
  ) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}/plan`, {
      method: 'PATCH',
      body: JSON.stringify(payload),
    });
  },

  gate(
    id: number,
    payload: {
      version: number;
      action: 'APPROVE' | 'REJECT_TO_CLARIFY' | 'REJECT_TO_PLAN';
      comment?: string;
    },
  ) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}/gate`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  reconcile(id: number) {
    return deliveryRequest<ReconcileResult>(`/api/deliveries/${id}/reconcile`, {
      method: 'POST',
    });
  },

  accept(
    id: number,
    payload: {
      version: number;
      action: 'ACCEPT' | 'REJECT_TO_EXEC';
      comment?: string;
      prMergedConfirmed?: boolean;
      writebackTitle?: string;
      writebackSummary?: string;
      writebackVisibility?: 'PROJECT' | 'OWNER';
    },
  ) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}/accept`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  close(id: number, payload: { version: number; reason: string }) {
    return deliveryRequest<DeliveryDetail>(`/api/deliveries/${id}/close`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },
};
