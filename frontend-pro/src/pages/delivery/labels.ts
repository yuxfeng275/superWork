export const STAGE_LABEL: Record<string, string> = {
  DRAFT: '草稿',
  CLARIFYING: '澄清中',
  PLANNING: '方案设计',
  WAITING_APPROVAL: '待拍板',
  EXECUTING: '执行中',
  IN_ACCEPTANCE: '待验收',
  CLOSED: '已完结',
  ABANDONED: '已放弃',
};

export const STAGE_TAG_COLOR: Record<string, string> = {
  DRAFT: 'default',
  CLARIFYING: 'processing',
  PLANNING: 'blue',
  WAITING_APPROVAL: 'warning',
  EXECUTING: 'processing',
  IN_ACCEPTANCE: 'cyan',
  CLOSED: 'success',
  ABANDONED: 'default',
};

export const TEMPLATE_LABEL: Record<string, string> = {
  CODE_BACKEND: '后端代码',
  CODE_FRONTEND: '前端代码',
  BUGFIX: '缺陷修复',
  DOC_PLAN: '非代码方案',
};

export const ROUND_STATUS_LABEL: Record<string, string> = {
  ACTIVE: '进行中',
  APPROVED: '已批准',
  REJECTED: '已打回',
  ACCEPT_REJECTED: '验收打回',
  CLOSED: '已完结',
  ABANDONED: '已放弃',
};

export const RUN_STATUS_LABEL: Record<string, string> = {
  PENDING: '待开始',
  QUEUED: '排队中',
  READY: '就绪',
  RUNNING: '运行中',
  STARTED: '已启动',
  WAITING_GATE: '待审批',
  WAITING_HUMAN: '待人工处理',
  SUCCEEDED: '成功',
  SUCCESS: '成功',
  PARTIAL: '部分完成',
  FAILED: '失败',
  UNKNOWN: '结果未知',
  CANCELLED: '已取消',
  CANCELED: '已取消',
  SKIPPED: '已跳过',
  IN_REVIEW: '待评审',
  APPROVED: '已采纳',
  REJECTED: '已打回',
};

export const AUDIT_ACTION_LABEL: Record<string, string> = {
  CREATE: '创建事项',
  UPDATE: '更新配置',
  CLARIFY: '需求澄清',
  GENERATE_PLAN: '生成方案',
  UPDATE_PLAN: '微调方案',
  GATE_APPROVE: '拍板批准',
  REJECT_TO_CLARIFY: '退回澄清',
  REJECT_TO_PLAN: '打回改方案',
  RECONCILE: '远端对账',
  REJECT_TO_EXEC: '验收打回',
  ACCEPT: '终验收通过',
  CLOSE: '关闭/废弃',
};

export const ARTIFACT_KIND_LABEL: Record<string, string> = {
  PATCH: '代码补丁',
  PLAN: '方案文档',
  DOC: '交付文档',
  DELIVERY: '交付稿',
  DRAFT: '草稿',
  PR: '拉取请求',
  MR: '合并请求',
  REPORT: '报告',
  TEST: '测试报告',
};

const lookupLabel = (map: Record<string, string>, value?: string | null) => {
  if (!value) return '—';
  const normalized = value.trim().toUpperCase();
  return map[value] ?? map[normalized] ?? value;
};

export const stageLabel = (stage?: string | null) =>
  lookupLabel(STAGE_LABEL, stage);

export const roundStatusLabel = (status?: string | null) =>
  lookupLabel(ROUND_STATUS_LABEL, status);

export const runStatusLabel = (status?: string | null) =>
  lookupLabel(RUN_STATUS_LABEL, status);

export const auditActionLabel = (action?: string | null) =>
  lookupLabel(AUDIT_ACTION_LABEL, action);

export const artifactKindLabel = (kind?: string | null) =>
  lookupLabel(ARTIFACT_KIND_LABEL, kind);
