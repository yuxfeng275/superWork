import {
  buildLoginRedirectUrl,
  clearStoredAuth,
} from "@/utils/authSession";

export interface CurrentUser {
  id: number;
  username: string;
  realName: string;
  role: string;
  email?: string;
  phone?: string;
  avatar?: string;
  passwordChangeRequired?: boolean;
}
export interface MenuTreeNode {
  id: number;
  name: string;
  icon?: string | null;
  path?: string | null;
  sortOrder?: number | null;
  children?: MenuTreeNode[];
}

export interface LoginResponse {
  accessToken: string;
  refreshToken: string;
  tokenType: string;
  expiresIn: number;
  /** 管理员重置密码后为 true：登录后必须先改密。 */
  passwordChangeRequired?: boolean;
  userInfo: CurrentUser;
}

export interface Requirement {
  id: number | string;
  reqNo?: string;
  title: string;
  project?: string;
  projectName?: string;
  businessLine?: string;
  type?: string;
  status?: string;
  priority?: string;
  owner?: string;
  source?: string;
  createdAt?: string;
  updatedAt?: string;
  expectDate?: string;
  description?: string;
  [key: string]: unknown;
}

export interface RequirementList {
  records: Requirement[];
  total: number;
  current: number;
  size: number;
}

export interface WorkItemRecord {
  recordKey: string;
  dataSource: "LOCAL" | "YUNXIAO";
  readOnly: boolean;
  id?: number;
  title: string;
  projectName?: string;
  projectFullPath?: string;
  assigneeName?: string;
  status?: string;
  normalizedStatus?: string;
  priority?: string;
  dueDate?: string;
  overdueIncomplete?: boolean;
  overdueDays?: number;
  requirementNo?: string;
  requirementTitle?: string;
  updatedAt?: string;
  [key: string]: unknown;
}

export interface OverviewResponse {
  records: WorkItemRecord[];
  tasks?: WorkItemRecord[];
  total: number;
  current: number;
  size: number;
  summary?: {
    totalCount?: number;
    pendingCount?: number;
    inProgressCount?: number;
    completedCount?: number;
    testedCount?: number;
    otherCount?: number;
    [key: string]: unknown;
  };
  analysis?: Record<string, unknown>;
}

export interface BusinessLine {
  id: number;
  name: string;
  description?: string;
  status: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface BusinessLinePage {
  records: BusinessLine[];
  total: number;
  current: number;
  size: number;
}

export interface ProjectTreeNode {
  id: number;
  businessLineId: number;
  parentId: number | null;
  level: number;
  name: string;
  fullPath: string;
  code: string;
  managerId: number | null;
  managerName?: string;
  status: number;
  children?: ProjectTreeNode[];
}

export interface ProjectRecord {
  id: number;
  businessLineId: number;
  parentId: number | null;
  name: string;
  code: string;
  managerId: number | null;
  status: number;
  fullPath?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface ProjectMember {
  id: number;
  projectId: number;
  userId: number;
  username?: string;
  realName?: string;
  role: string;
}

export type KeyMatterDeadlineCategory = "OVERDUE" | "DUE_SOON";

export interface KeyMatterDeadlineReminderItem {
  id: number;
  title: string;
  projectName?: string | null;
  priority?: string | null;
  status?: string | null;
  progress?: number | null;
  plannedCompletionDate: string;
  category: KeyMatterDeadlineCategory;
  overdueDays: number;
  remainingDays: number;
  reminderWindowDays?: number;
}

export interface KeyMatterDeadlineReminderResponse {
  today: string;
  dueSoonWindowDays: number;
  overdueCount: number;
  dueSoonCount: number;
  overdue: KeyMatterDeadlineReminderItem[];
  dueSoon: KeyMatterDeadlineReminderItem[];
}

/** 项目绑定的 HTTPS 代码仓库（夜间代码类任务的落点）。 */
export interface ProjectGitRepo {
  id: number;
  projectId: number;
  name?: string;
  repoUrl: string;
  defaultBranch?: string;
  workDir?: string;
  agent?: string;
  credentialRef?: string;
  /** 1 = 启用，0 = 停用 */
  enabled: number;
  createdAt?: string;
  updatedAt?: string;
}

/** 保存（新增/更新）项目仓库绑定：不传 id 为新增，传 id 为更新。 */
export interface ProjectGitRepoSavePayload {
  id?: number;
  name?: string;
  repoUrl: string;
  defaultBranch?: string;
  workDir?: string | null;
  agent?: string;
  credentialRef?: string | null;
  enabled?: boolean;
}

/** project_fact 来源类型：文件投递 / 人工说明 / 聊天记录 / 夜间制品。 */
export type ProjectFactSourceType =
  | "FILE_UPLOAD"
  | "NOTE"
  | "CHAT_EXPORT"
  | "ARTIFACT";

/** 可见范围：项目内 / 仅本公司 / 仅自己可见。 */
export type ProjectFactVisibility = "PROJECT" | "PRIVATE_COMPANY" | "OWNER";

/** 项目统一事实（project_fact）：夜间 agent 干活前先读它，投递箱写的也是它。 */
export interface ProjectFact {
  id: number;
  projectId: number;
  sourceType: ProjectFactSourceType | string;
  /** 源主键或 URL */
  sourceRef?: string;
  /** 投递箱文件回执：canonical ai_file.id；旧 file:project:sha 记录为空 */
  fileId?: number;
  /** 读取时按文件/事实交集算出的有效范围；仅展示，不落库 */
  effectiveVisibility?: ProjectFactVisibility | string;
  actorId?: number | null;
  happenedAt?: string;
  title?: string;
  body?: string;
  digest?: string;
  visibility?: ProjectFactVisibility | string;
  createdAt?: string;
}

/**
 * 事实汇总（投递箱顶部几个数字，工作台「未归类」那一行也用它）。
 * 只统计当前用户可见的事实；口径是 created_at（「新增」），不是 happened_at。
 */
export interface ProjectFactsSummary {
  /** 各来源类型条数，如 { FILE_UPLOAD: 3, NOTE: 1 } */
  bySource?: Record<string, number> | null;
  total?: number;
  /** 低质事实条数（body 空且 digest 短） */
  lowQuality?: number;
  /** 最近 24 小时新增条数 */
  last24h?: number;
  /**
   * 未归类邮件数；服务端统计失败时给 null，界面上别当 0 显示。
   * ⚠️ **用户级**口径：同一个数字在每个项目汇总里都会出现，跨项目相加 = 重复计算，
   * 要跨项目汇总只能取第一个非 null 的值，别求和。
   */
  ungrouped?: number | null;
  /** 本周是否 0 新增（SOP 提醒用） */
  thisWeekZero?: boolean;
  /**
   * 待补文件数（投上来但没有正文）：**项目级**口径，同一个文件只算在它自己的项目里，
   * 所以可以跨项目求和。缺了显示占位，不拿别的数凑。
   */
  ungroupedFiles?: number | null;
  /**
   * 文件名命中敏感规则、被隔离的条数：服务端**恒为 null**（是否隔离只有本机客户端知道），
   * 不参与跨项目求和的「敏感文件」数字，界面上别当 0，也别拿 ungroupedFiles 凑。
   */
  isolated?: number | null;
  /**
   * 统计是否被截断（true = 只覆盖前 N 条，上面这些数字都只是**下限**）。
   * 界面不能把它当确定值展示，要明确提示「数字为下限」。
   */
  truncated?: boolean;
}

/** 投递聊天记录时的一条消息（前端把「[时间] 姓名: 内容」解析成它）。 */
export interface ProjectFactChatMessage {
  sender: string;
  time?: string;
  text: string;
}

export interface CustomerContact {
  id: number;
  projectId: number;
  name: string;
  company?: string;
  position?: string;
  phone?: string;
  email?: string;
  isActive: number;
  createdAt?: string;
  updatedAt?: string;
}

export interface UserRecord {
  id: number;
  username?: string;
  realName: string;
  role?: string;
  email?: string;
  phone?: string;
  status?: string | number | null;
  createTime?: string;
  createdAt?: string;
}

export type SystemConfigValueType =
  | "STRING"
  | "PASSWORD"
  | "BOOLEAN"
  | "URL"
  | "NUMBER";
export interface SystemConfigGroupSummary {
  groupCode: string;
  groupName: string;
  description?: string;
  itemCount: number;
  configuredCount: number;
}
export interface SystemConfigItem {
  key: string;
  name: string;
  description?: string;
  valueType: SystemConfigValueType;
  value?: string;
  sensitive: boolean;
  configured: boolean;
  required: boolean;
  sortOrder: number;
}
export interface SystemConfigGroup {
  groupCode: string;
  groupName: string;
  description?: string;
  items: SystemConfigItem[];
}
export interface RoleRecord {
  id: number;
  code: string;
  name: string;
  description?: string;
  status: number;
  createdAt?: string;
}
export interface MenuRecord {
  id: number;
  parentId?: number | null;
  name: string;
  icon?: string;
  path?: string;
  component?: string;
  sortOrder?: number;
  visible?: number;
  status?: number;
  children?: MenuRecord[];
}
export interface PermissionRecord {
  id: number;
  code: string;
  name: string;
  description?: string;
  type?: string;
  menuId?: number | null;
}
export interface RoleAuthorization {
  menuIds: number[];
  permissionIds: number[];
  dataScope?: string;
  dataScopeValue?: string;
}
export interface RequirementDesignPlan {
  version: string;
  entries: Record<string, unknown>[];
}
export interface RequirementPlanChange {
  workType: string;
  selected: boolean;
  estimatedHours?: number;
  plannedCompletedAt?: string;
}
export interface WorkflowConfig {
  id: number;
  requirementType: string;
  currentStatus?: string;
  nextStatus?: string;
  fromStatus?: string;
  toStatus?: string;
  transitionName?: string;
  conditionType?: string;
  allowedRoles?: string | string[];
  isActive?: number;
  sortOrder?: number;
}
export type AiConnectorAuthType =
  | "BASIC"
  | "TOKEN"
  | "MCP"
  | "SEEYON"
  | "WECOM"
  | "MAIL";
export interface AiConnectorView {
  id: number;
  code: string;
  name: string;
  authType: AiConnectorAuthType;
  baseUrl: string;
  mcpUrl?: string;
  testPath?: string;
  queryPath?: string;
  readPath?: string;
  /** 系统专属参数（JSON），键值缺省即删除 */
  extraConfig: Record<string, unknown>;
  usernameConfigured: boolean;
  passwordConfigured: boolean;
  tokenConfigured: boolean;
  /** 机器人通道 Bot Secret 是否已配置（写入型字段不回显） */
  botSecretConfigured: boolean;
  enabled: boolean;
  ready: boolean;
  hint: string;
  lastTestStatus?: "SUCCESS" | "FAILED" | null;
  lastTestMessage?: string;
  lastTestedAt?: string;
  builtIn: boolean;
  sortOrder: number;
}
export interface AiConnectorSavePayload {
  code?: string;
  name?: string;
  authType?: AiConnectorAuthType;
  baseUrl?: string;
  mcpUrl?: string;
  testPath?: string;
  queryPath?: string;
  readPath?: string;
  extraConfig?: Record<string, unknown>;
  username?: string;
  password?: string;
  token?: string;
  /** 机器人通道 Bot Secret（写入型，留空表示不修改） */
  botSecret?: string;
  enabled?: boolean;
  sortOrder?: number;
}

/** wecom-cli 机器人通道状态（Bot ID + Secret 授权）。 */
export interface WecomCliStatus {
  cliInstalled: boolean;
  authorized: boolean;
  botId: string | null;
  hint: string;
}

/** 机器人授权结果：Bot 凭证授权与扫码授权共用口径。 */
export interface WecomCliAuthorizeResult {
  authorized: boolean;
  botId: string | null;
  hint: string;
}

/** 扫码授权会话：base64 PNG 二维码 + 过期时间戳（毫秒），5 分钟有效。 */
export interface WecomCliQrSession {
  sessionId: string;
  imageBase64: string;
  expireAt: number;
}

export type WecomCliQrPollStatus =
  | "pending"
  | "authorized"
  | "expired"
  | "failed";

/** 扫码轮询结果；authorized 后带 botId，expired/failed 带 hint。 */
export interface WecomCliQrPollResult {
  status: WecomCliQrPollStatus;
  botId?: string;
  hint?: string;
}

export type WecomCliCapabilityState =
  | "AVAILABLE"
  | "EXPIRED"
  | "UNAUTHORIZED"
  | "UNAVAILABLE"
  | "ERROR";

/** 品类授权矩阵项；message 为企微原文（未授权时含续期引导，可能带 markdown 链接）。 */
export interface WecomCliCapability {
  service: string;
  label: string;
  state: WecomCliCapabilityState;
  message: string;
}

export interface AiModelView {
  id: number;
  /** 提供方编码（可与连接器同名作回落，也可自定义如 openai） */
  providerCode: string;
  providerName: string;
  /** 接入是否就绪：自带地址+Key，或同名连接器 READY */
  providerReady: boolean;
  apiProtocol: string;
  model: string;
  displayName: string;
  baseUrl?: string;
  apiKeyConfigured: boolean;
  assistantEnabled: boolean;
  digestEnabled: boolean;
  decisionEnabled: boolean;
  isDefault: boolean;
  enabled: boolean;
  sortOrder: number;
}
export interface AiModelSavePayload {
  providerCode?: string;
  apiProtocol?: string;
  model?: string;
  displayName?: string;
  baseUrl?: string;
  apiKey?: string;
  clearApiKey?: boolean;
  assistantEnabled?: boolean;
  digestEnabled?: boolean;
  decisionEnabled?: boolean;
  isDefault?: boolean;
  enabled?: boolean;
  sortOrder?: number;
}
/** 拉取远程模型列表：id 优先（用已存凭据），否则按表单地址/Key/提供方回落 */
export interface AiModelRemoteListPayload {
  id?: number;
  providerCode?: string;
  baseUrl?: string;
  apiKey?: string;
}
/** 模型连接测试请求（未保存的表单内容） */
export interface AiModelTestPayload {
  id?: number;
  providerCode?: string;
  apiProtocol?: string;
  model?: string;
  baseUrl?: string;
  apiKey?: string;
}
export interface AiModelTestResult {
  success: boolean;
  message: string;
  latencyMs?: number | null;
}
export interface AiAgentModelOption {
  provider: string;
  model: string;
  label: string;
}
export interface AiConnectorStatus {
  code: string;
  name: string;
  status: string;
  hint: string;
}
export interface AiAgentSessionSummary {
  id: number;
  title: string;
  provider: string;
  model: string;
  updatedAt: string;
  messageCount: number;
}
export interface AiAgentMessage {
  role?: string;
  content?: unknown;
  [key: string]: unknown;
}
export interface AiAgentSession {
  id: number;
  title: string;
  provider: string;
  model: string;
  updatedAt: string;
  messages: AiAgentMessage[];
}
export interface AiAgentStreamEvent {
  type: string;
  [key: string]: unknown;
}
function aiAgentContentPart(item: unknown, role: string): boolean {
  if (!item || typeof item !== "object" || Array.isArray(item)) return false;
  const part = item as Record<string, unknown>;
  if (part.type === "text") return typeof part.text === "string";
  if (part.type === "image") return role !== "assistant"
    && typeof part.data === "string" && typeof part.mimeType === "string";
  if (part.type === "thinking") return role === "assistant" && typeof part.thinking === "string";
  if (part.type === "toolCall") return role === "assistant"
    && typeof part.id === "string" && typeof part.name === "string"
    && !!part.arguments && typeof part.arguments === "object" && !Array.isArray(part.arguments);
  return false;
}

export function completedAiAgentMessages(event: AiAgentStreamEvent): AiAgentMessage[] | undefined {
  if (event.type !== "run_end" || !Array.isArray(event.newMessages)) return undefined;
  const valid = event.newMessages.every((item: unknown) => {
    if (!item || typeof item !== "object" || Array.isArray(item)) return false;
    const { role, content } = item as AiAgentMessage;
    if (role !== "user" && role !== "assistant" && role !== "toolResult") return false;
    if (role === "toolResult" && typeof (item as AiAgentMessage).toolCallId !== "string") return false;
    return typeof content === "string" || (Array.isArray(content)
      && content.every((part) => aiAgentContentPart(part, role)));
  });
  return valid ? event.newMessages : undefined;
}

export interface AiAgentUsageSummary {
  todayRuns: number;
  todayTokens: number;
  monthRuns: number;
  monthTokens: number;
  totalRuns: number;
  totalTokens: number;
  totalCostUsd: number;
}
export interface AiProactiveSuggestion {
  id: number;
  kind: string;
  title: string;
  body?: string | null;
  prompt: string;
  /** 点「去做」时预填的草稿正文；老数据可能为空，回退到 prompt */
  draft?: string | null;
  targetPath?: string | null;
  score: number;
}
export interface AiProactiveStats {
  days: number;
  total: number;
  done: number;
  dismissed: number;
  /** 条件自愈被系统收回的条数，不计入采纳/打扰分母 */
  autoResolved: number;
  open: number;
  adoptRate: number;
  noiseRate: number;
  pushes: number;
  pushesSent: number;
  byKind: {
    kind: string;
    total: number;
    done: number;
    dismissed: number;
    autoResolved: number;
    open: number;
    adoptRate: number;
    noiseRate: number;
  }[];
}
export interface AiAgentAttachmentItem {
  id: number;
  fileName: string;
  contentType?: string;
  sizeBytes?: number;
  createdAt?: string;
}
export interface AiNotice {
  kind: string;
  date: string;
  title?: string;
  message?: string;
  body?: string;
  link?: string;
  read?: boolean;
  createdAt?: string;
  [key: string]: unknown;
}
/** 晨报里的一条安排（AiBrief.content 内嵌 items 的元素）。 */
export interface AiBriefItem {
  title: string;
  why?: string;
  links?: string[];
}
/** AI 晨报（夜间任务生成）；content 为 JSON 字符串，形如 {"items":[...]}。 */
export interface AiBrief {
  id: number;
  userId: number;
  projectId?: number | null;
  briefDate: string;
  content?: string | null;
  sourceTask?: string | null;
  deliveredAt?: string | null;
  createdAt?: string;
}
/** AI 制品：夜间 agent 产出、白天人评审（方案 / 补丁 / 修复说明 / 清单等）。 */
export interface AiArtifact {
  id: number;
  projectId?: number | null;
  /** 产出者（夜间运行注册的身份） */
  ownerUserId?: number | null;
  /** agent-autoloop 任务号，回溯用 */
  taskId?: string | null;
  /** PLAN / PATCH / FIX_NOTE / REVIEW_FIX / CHECKLIST */
  kind?: string;
  title: string;
  content?: string | null;
  /** JSON：project_fact.id 列表，无证据不许进评审 */
  evidence?: string | null;
  repoId?: number | null;
  branch?: string | null;
  /** DRAFT / IN_REVIEW / APPROVED / REJECTED / APPLIED */
  status?: string;
  /** 驳回原因（REJECTED 必填） */
  rejectReason?: string | null;
  reviewerId?: number | null;
  decidedAt?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
}
export interface EmailAccount {
  configured: boolean;
  enabled: boolean;
  provider: string;
  emailAddress?: string;
  credentialConfigured: boolean;
  connectionStatus?: string;
  lastTestedAt?: string;
  lastSyncAt?: string;
  lastSyncStatus?: string;
  lastSyncMessage?: string;
}
export interface EmailMessageSummary {
  id: number;
  messageId: string;
  subject?: string;
  fromName?: string;
  fromAddress: string;
  receivedAt: string;
  preview?: string;
  projectId?: number;
  projectName?: string;
  projectFullPath?: string;
  hasAttachments: boolean;
  attachmentCount: number;
}
export interface EmailMessagePage {
  records: EmailMessageSummary[];
  total: number;
  size: number;
  current: number;
  pages?: number;
}
export interface EmailAttachment {
  fileName: string;
  contentType?: string;
  size: number;
}
export interface EmailInterpretation {
  status: string;
  disposition?: string;
  summary?: string;
  senderIntent?: string;
  keyPoints: string[];
  actionItems: Array<{
    content?: string;
    deadline?: string;
    priority?: string;
  }>;
  risks: string[];
  replySuggestion?: string;
  model?: string;
  errorMessage?: string;
  generatedAt?: string;
}
export interface EmailMessageDetail extends EmailMessageSummary {
  groupingReason?: string;
  toAddresses: string[];
  ccAddresses: string[];
  textBody: string;
  attachments: EmailAttachment[];
  interpretation: EmailInterpretation;
}
export interface EmailDigestItem {
  messageId: number;
  title?: string;
  subject?: string;
  sender?: string;
  content?: string;
  summary?: string;
  action?: string;
  deadline?: string;
}
export interface EmailDailyDigest {
  id?: number;
  businessDate: string;
  status: string;
  generationMode?: string;
  generatedModel?: string;
  overview?: string;
  mailCount: number;
  topics: Array<{
    title: string;
    summary: string;
    status: string;
    messageIds: number[];
  }>;
  progressItems: Array<{
    title: string;
    status: string;
    detail: string;
    messageIds: number[];
  }>;
  importantItems: EmailDigestItem[];
  todos: EmailDigestItem[];
  risks: EmailDigestItem[];
  replySuggestions: EmailDigestItem[];
  generatedAt?: string;
  pushStatus?: string;
  pushMessage?: string;
  feedback?: string | null;
}
export interface EmailSyncStatus {
  status: string;
  startedAt?: string;
  finishedAt?: string;
  completedAt?: string;
  syncedCount?: number;
  count?: number;
  message?: string;
  error?: string;
}
export interface EmailProjectGroup {
  projectId?: number;
  projectName: string;
  projectFullPath: string;
  mailCount: number;
}
export interface EmailSenderCompanyGroup {
  domain: string;
  companyName: string;
  mailCount: number;
}
export interface EmailWeComMapping {
  configured: boolean;
  enabled: boolean;
  weComUserId?: string;
}
export type EmailGroupingJobState = "IDLE" | "RUNNING" | "SUCCESS" | "FAILED";
export interface EmailGroupingJobStatus {
  status: EmailGroupingJobState;
  total: number;
  processed: number;
  grouped: number;
  ungrouped: number;
  message?: string;
  startedAt?: string;
  finishedAt?: string;
}
export interface EmailConvertResult {
  actionType: "TASK" | "ISSUE" | "KEY_MATTER";
  targetId: number;
  targetTitle: string;
  created: boolean;
}
export interface EmailActionLink {
  id: number;
  messageId: number;
  itemKind: string;
  itemTitle: string;
  actionType: string;
  targetId: number;
  targetTitle?: string;
  status: "OPEN" | "CLOSED";
  closedAt?: string;
  createdAt?: string;
}
export interface EmailReplyResult {
  replyId: number;
  status: "SENT" | "FAILED";
  errorMessage?: string;
}
export interface EmailValueMetrics {
  monthStart: string;
  converted: number;
  closed: number;
  closeRate?: number | null;
  digests: number;
  useful: number;
  useless: number;
  avgResponseMinutes?: number | null;
}

export type SalesOpportunityType = "线索" | "商机";
export type SalesOpportunityStatus =
  | "初步接触"
  | "需求确认"
  | "方案报价"
  | "商务谈判"
  | "暂停推进"
  | "已成交"
  | "已流失";

export interface SalesOpportunity {
  id: number;
  name: string;
  customer?: string;
  type: SalesOpportunityType;
  status: SalesOpportunityStatus;
  amount?: number;
  owner?: string;
  businessLine?: string;
  nextFollowUp?: string;
  nextFollowUpAt?: string | null;
  followUpState?: string;
  lastFollowUpAt?: string | null;
  createdAt?: string;
  probability?: number;
  expectedClose?: string;
  source?: string;
  note?: string;
  quotedAmount?: number;
  quotationCount?: number;
  lastQuotationAt?: string;
  wonQuotationId?: number;
  grossMarginRate?: number;
}

export interface SalesOpportunityFollowUp {
  id: number;
  opportunityId: number;
  followUpAt: string;
  follower: string;
  content: string;
  status: SalesOpportunityStatus;
  probability: number;
  nextFollowUp?: string;
  createdAt?: string;
}

/** 企微跟进问句状态：已发问 → 已回复 → 已解析 → 已确认入账（或过期） */
export type OpportunityFollowupPromptState =
  | "SENT"
  | "REPLIED"
  | "PARSED"
  | "CONFIRMED"
  | "EXPIRED";

/**
 * 企微问句台账：一条问句的发送/回复/解析结果。
 * parsedJson 是后端存的 JSON 字符串，形如
 * {"stage":null,"probability":5,"nextAt":"2026-11-18T09:00:00",...}，前端按需解析。
 */
export interface OpportunityFollowupPrompt {
  id: number;
  opportunityId: number;
  targetUserId?: number | null;
  wecomUserid?: string | null;
  remindStage?: string | null;
  channel?: string | null;
  questionText?: string | null;
  sentAt?: string | null;
  repliedAt?: string | null;
  replyText?: string | null;
  parsedJson?: string | null;
  state: OpportunityFollowupPromptState;
  dedupeKey?: string | null;
  createdAt?: string | null;
}

/** AI 教练状态：PENDING/GENERATING 需要前端轮询，SUCCESS/FAILED 为终态 */
export type OpportunityCoachStatus =
  | "PENDING"
  | "GENERATING"
  | "SUCCESS"
  | "FAILED";

/**
 * AI 教练建议内容：后端已把模型输出校验并解析成对象，前端不再自己 JSON.parse。
 * 字段全部可选——老数据/模型缺项时不该让整张卡片炸掉。
 */
export interface OpportunityCoachContent {
  readiness?: {
    score?: number;
    missing?: string[];
  };
  diagnosis?: string;
  risks?: string[];
  questions?: {
    question: string;
    why?: string;
    expect?: string;
  }[];
  solutions?: {
    title: string;
    pitch?: string;
    evidence?: string;
  }[];
  nextActions?: {
    action: string;
    when?: string;
    owner?: string;
  }[];
  probabilitySuggestion?: {
    value?: number;
    reason?: string;
  };
}

/** 一次 AI 教练生成记录；接口按时间倒序返回，取 [0] 即最新 */
export interface OpportunityCoach {
  id: number;
  status: OpportunityCoachStatus;
  triggerSource?: string | null;
  createdAt?: string | null;
  generatedAt?: string | null;
  model?: string | null;
  error?: string | null;
  content?: OpportunityCoachContent | null;
}

export interface SalesOpportunitySupportWorklog {
  id: number;
  opportunityId: number;
  supportDate: string;
  supporter: string;
  hours: number;
  supportType: string;
  content: string;
  createdAt?: string;
}

export interface QuotationPolicy {
  id: number;
  name: string;
  type: string;
  templateId?: number;
  taxMode: string;
  minDiscountRate?: number;
  approvalRequired?: number;
  version: number;
  status: string;
  effectiveDate?: string;
  expiryDate?: string;
  createdBy?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface QuotationPolicyItem {
  id: number;
  policyId: number;
  section: string;
  category?: string;
  itemKey: string;
  itemName: string;
  description?: string;
  priceDescription?: string;
  isRequired: number;
  unitPrice?: number;
  costPrice?: number;
  taxRate?: number;
  chargeMethod?: string;
  chargeBaseSection?: string;
  chargeRate?: number;
  firstYearFree?: number;
  chargeUnit?: string;
  remark?: string;
  sortOrder: number;
}

export interface QuotationLineItem {
  id: number;
  quotationId: number;
  policyItemId?: number;
  section: string;
  sectionCode?: string;
  category?: string;
  itemName: string;
  description?: string;
  priceDescription?: string;
  isSelected: number;
  quantity: number;
  unitPriceExTax?: number;
  costPriceExTax?: number;
  isCustom?: number;
  isFirstYearFree?: number;
  priceOverrideReason?: string;
  taxRate?: number;
  discountRate: number;
  subtotalExTax?: number;
  subtotalInclTax?: number;
  chargeMethod?: string;
  remark?: string;
  sortOrder: number;
}

export interface QuotationBrandScope {
  id: number;
  quotationId: number;
  brand?: string;
  store?: string;
  description?: string;
  target?: string;
  sortOrder: number;
}

export interface Quotation {
  id: number;
  quotationNo: string;
  policyId?: number;
  opportunityId?: number;
  opportunityName?: string;
  templateId?: number;
  variantId?: number;
  variantName?: string;
  versionNo?: number;
  baseQuotationId?: number;
  isPreferred?: number;
  preferredAt?: string;
  discountOverride?: number;
  grossMarginRate?: number;
  snapshotJson?: string;
  boundContractNo?: string;
  availableTransitions?: string[];
  expireAt?: string;
  dueSoon?: boolean;
  taxMode: string;
  customerName?: string;
  contactPerson?: string;
  contactPhone?: string;
  contactEmail?: string;
  deliveryPeriod?: string;
  quoteDate: string;
  validityDays?: number;
  currency?: string;
  invoiceType?: string;
  firstYearTotalExTax?: number;
  firstYearTotalInclTax?: number;
  subsequentYearTotalExTax?: number;
  subsequentYearTotalInclTax?: number;
  quotationNote?: string;
  status: string;
  createdBy?: string;
  createdAt?: string;
  updatedAt?: string;
  lineItems?: QuotationLineItem[];
  brandScopes?: QuotationBrandScope[];
}

export interface QuotationListVO extends Pick<
  Quotation,
  | "id"
  | "quotationNo"
  | "customerName"
  | "firstYearTotalInclTax"
  | "status"
  | "quoteDate"
  | "opportunityName"
  | "opportunityId"
  | "variantId"
  | "variantName"
  | "versionNo"
  | "isPreferred"
  | "grossMarginRate"
  | "discountOverride"
  | "validityDays"
  | "expireAt"
  | "dueSoon"
> {
  firstYearTotalExTax?: number;
  [key: string]: unknown;
}

export interface QuotationLineItemOverride {
  policyItemId?: number;
  lineItemId?: number;
  isSelected?: boolean;
  quantity?: number;
  discountRate?: number;
  unitPriceExTax?: number;
  costPriceExTax?: number;
  taxRate?: number;
  priceOverrideReason?: string;
  isCustom?: boolean;
  isFirstYearFree?: boolean;
  remove?: boolean;
  section?: string;
  itemName?: string;
  description?: string;
  sortOrder?: number;
}

export interface QuotationPricingResult {
  lineItems: QuotationLineItem[];
  firstYearTotalExTax?: number;
  firstYearTotalInclTax?: number;
  subsequentYearTotalExTax?: number;
  subsequentYearTotalInclTax?: number;
  grossProfitExTax?: number;
  grossMarginRate?: number;
  effectiveDiscount?: number;
  floorDiscount?: number;
  discountOverride: boolean;
  violations: string[];
}

export interface QuotationTemplate {
  id: number;
  name: string;
  type: string;
  title?: string;
  issuer?: string;
  defaultValidityDays?: number;
  defaultDeliveryPeriod?: string;
  invoiceType?: string;
  status: string;
  createdBy?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface QuotationTemplateClause {
  id?: number;
  templateId?: number;
  section: string;
  title?: string;
  content?: string;
  isEnabled?: number;
  sortOrder?: number;
}

export interface QuotationVariant {
  id: number;
  opportunityId?: number;
  name: string;
  description?: string;
  latestQuotationId?: number;
  variantStatus?: string;
  createdBy?: string;
  createdAt?: string;
}

export interface QuotationDiscountRequest {
  id: number;
  quotationId: number;
  requestedBy?: string;
  requestedDiscount?: number;
  floorDiscount?: number;
  grossMarginRate?: number;
  reason?: string;
  status: "PENDING" | "APPROVED" | "REJECTED";
  approver?: string;
  approvedAt?: string;
  comment?: string;
  createdAt?: string;
}

export interface QuotationApprovalLog {
  id: number;
  quotationId: number;
  fromStatus?: string;
  toStatus?: string;
  action?: string;
  operator?: string;
  comment?: string;
  createdAt?: string;
}

export interface QuotationGenerateRequest {
  policyId: number;
  opportunityId?: number;
  customerName: string;
  contactPerson?: string;
  contactPhone?: string;
  contactEmail?: string;
  deliveryPeriod?: string;
  lineItemOverrides: QuotationLineItemOverride[];
  templateId?: number;
  variantName?: string;
  quoteDate?: string;
  validityDays?: number;
}

export type WeeklyReportStatus =
  | "PENDING"
  | "GENERATING"
  | "DRAFT"
  | "CONFIRMED"
  | "PUBLISHED"
  | "GENERATION_FAILED";

export interface WeeklyReportSheetTargetInfo {
  dateRangeLabel: string;
  teamName: string;
  sheetName: string;
  sheetUrl: string;
  minutesUrl?: string | null;
}

export interface WeeklyReportVO {
  id: number;
  weekStartDate: string;
  periodEndDate: string;
  wecomSummary?: string | null;
  manualNotes?: string | null;
  /** 生成提示词：引导 AI 生成周报的侧重点 */
  generationPrompt?: string | null;
  coreWork?: string | null;
  kpiSection?: string | null;
  risks?: string | null;
  nextWeekPlan?: string | null;
  minutesMarkdown?: string | null;
  status: WeeklyReportStatus;
  generationModel?: string | null;
  /** 生成使用的模型提供方编码与展示名 */
  generationProvider?: string | null;
  generationProviderName?: string | null;
  generationMode?: string | null;
  generationError?: string | null;
  yuqueDocUrl?: string | null;
  yuqueTocStatus?: "VERIFIED" | "MOVED" | "NOT_FOUND" | null;
  /** 最近一次目录挂载失败原因 */
  yuqueTocMessage?: string | null;
  sheetSyncStatus?: "PENDING" | "MANUAL_DONE" | "API_FAILED" | null;
  sheetSyncedAt?: string | null;
  wecomPushStatus?: string | null;
  wecomPushedAt?: string | null;
  createdAt?: string;
  updatedAt?: string;
  editable: boolean;
  /** 当前用户是否有 weekly:manage；false 时前端禁用编辑/生成/发布 */
  canManage?: boolean;
  factsPreview: Array<{ title: string; status: string }>;
  sheetTargetInfo?: WeeklyReportSheetTargetInfo | null;
}

/** 待交付确认功能已迁移至项目利润页（V100 delivery_confirmation，明细级确认）；旧的 月×业务线×销售 聚合确认已下线。 */

export interface WeeklyReportGenerationModel {
  configured: boolean;
  providerCode?: string | null;
  providerName?: string | null;
  model?: string | null;
  baseUrl?: string | null;
}

export interface WeeklyReportFacts {
  weekStart: string;
  periodEnd: string;
  keyMatters: Array<{
    id: number;
    title: string;
    projectName?: string | null;
    ownerName?: string | null;
    priority?: string | null;
    status?: string | null;
    progress?: number | null;
    progressSummary?: string | null;
    issues?: string | null;
    nextWeekPlan?: string | null;
    supportNeeded?: string | null;
  }>;
  finance: {
    month: string;
    newContractAmount: number;
    deliveredAmount: number;
    cumulativeReceivable: number;
  };
  lastWeekReport: {
    exists: boolean;
    weekStart?: string;
    status?: string;
    nextWeekPlan?: string | null;
    risks?: string | null;
  };
  opportunities?: Array<{
    id: number;
    opportunityId?: number | null;
    opportunityName?: string | null;
    customer?: string | null;
    owner?: string | null;
    follower?: string | null;
    status?: string | null;
    probability?: number | null;
    content?: string | null;
    nextFollowUp?: string | null;
    followUpAt?: string | null;
  }>;
}

export interface WorktimeSyncLog {
  id: number;
  syncType: "contract" | "worklog" | "cost" | "bl_profit";
  scope: string | null;
  status: "running" | "success" | "failed";
  totalCount: number;
  upsertCount: number;
  pendingCount: number;
  message: string | null;
  triggeredBy: "schedule" | "manual";
  startedAt: string | null;
  finishedAt: string | null;
}

export interface BizLineProfitRow {
  id?: number;
  /** 归属月份 YYYY-MM；YTD 小计行为 "YTD"，总计行为 null */
  yearMonth: string | null;
  worktimeBusinessLineId?: number | null;
  worktimeBusinessLineName: string;
  businessLineId?: number | null;
  groupName?: string | null;
  revenue: number | null;
  smsCost?: number | null;
  directCost?: number | null;
  platformFee?: number | null;
  compensation?: number | null;
  outsourcing?: number | null;
  softwareGift?: number | null;
  totalHours: number | null;
  hoursRatio?: number | null;
  expense1?: number | null;
  laborCost1?: number | null;
  grossProfit: number | null;
  grossProfitRate: number | null;
  marketingCost?: number | null;
  laborCost2Sales?: number | null;
  laborCost3Backend?: number | null;
  laborCost3Tech?: number | null;
  laborCost3Rd?: number | null;
  expense2?: number | null;
  netProfit: number | null;
  netProfitRate: number | null;
  syncedAt?: string | null;
}

export interface BizLineProfitLineGroup {
  businessLineId: number | null;
  businessLineName: string;
  groupName: string | null;
  /** 月度行（按 yearMonth 升序） */
  months: BizLineProfitRow[];
  /** 该业务线 YTD 小计 */
  ytd: BizLineProfitRow;
}

export interface BizLineProfitReport {
  year: number;
  lines: BizLineProfitLineGroup[];
  /** 全业务线 YTD 总计 */
  totalYtd: BizLineProfitRow;
}

/** 项目利润表：行类型 PROJECT | SALES | LINE_OTHER | TOTAL | RESIDUAL | SUMMARY */
export type ProjectProfitRowType =
  | "PROJECT"
  | "SALES"
  | "LINE_OTHER"
  | "TOTAL"
  | "RESIDUAL"
  | "SUMMARY";

export interface ProjectProfitRow {
  rowType: ProjectProfitRowType;
  /** '项目' | '销售' | '差额'（TOTAL/SUMMARY 为 null） */
  category: string | null;
  projectId: number | null;
  projectName: string | null;
  /** editable=true 仅 full 线真实项目行 */
  editable: boolean;
  revenue: number | null;
  /** 未确认待交付合同金额（未税，元）：仅预估块有值，仅展示不计入成本与利润 */
  unconfirmedRevenue?: number | null;
  smsCost: number | null;
  directCost: number | null;
  platformFee: number | null;
  compensation: number | null;
  outsourcing: number | null;
  softwareGift: number | null;
  /** 工时（人月） */
  hours: number | null;
  /** 人工成本（元） */
  cost: number | null;
  grossProfit: number | null;
  grossProfitRate: number | null;
}

export interface PendingDeliveryEntry {
  /** revenue_contract_entry.id（确认/取消的操作主键） */
  id: number;
  contractNo: string | null;
  contractName: string | null;
  customer: string | null;
  itemDesc: string | null;
  /** 应收金额（含税，元） */
  receivableAmount: number | null;
  /** 提交合同的人 = 工时系统承接人（缺省报价人） */
  salesOwner: string | null;
  serviceEndDate: string | null;
  /** 工时系统实际交付日期；null=未交付 */
  deliveryDate: string | null;
  /** 是否已完成交付（工时系统已补录实际交付日期） */
  delivered: boolean;
  /** 预计交付月份 YYYY-MM；null=未定 */
  expectedMonth: string | null;
  businessLineName: string | null;
  projectName: string | null;
  overdue: boolean;
  confirmed: boolean;
  confirmedByName: string | null;
  confirmedAt: string | null;
}

export interface PendingDeliveryGroup {
  /** 预计交付月份 YYYY-MM；null=未定月份 */
  month: string | null;
  label: string;
  /** overdue=已逾期；unknown=未定月份；null=正常 */
  warning: 'overdue' | 'unknown' | null;
  entryCount: number;
  confirmedCount: number;
  /** 已确认且工时系统已有实际交付时间的笔数 */
  deliveredCount: number;
  /** 含税合计（元） */
  totalAmount: number;
  confirmedAmount: number;
  /** 已交付部分含税合计（元） */
  deliveredAmount: number;
  entries: PendingDeliveryEntry[];
}

export interface PendingDeliveryReport {
  year: number;
  currentMonth: string;
  groups: PendingDeliveryGroup[];
}

export interface ProjectProfitLine {
  businessLineId: number;
  businessLineName: string;
  revenueMode: string;
  rows: ProjectProfitRow[];
  total: ProjectProfitRow;
  residual: ProjectProfitRow;
}

export interface ProjectProfitBlock {
  /** '2026-01' | 'H1' | 'H2' | 'YEAR' */
  key: string;
  /** '1月' | 'H1' | 'H2' | '全年' */
  label: string;
  lines: ProjectProfitLine[];
  /** 跨业务线汇总行（rowType=SUMMARY）= Σ 块内各业务线合计，随业务线过滤联动；块内无业务线时为 null */
  summary: ProjectProfitRow | null;
  /** true=在途月份预估块（当月镜像未同步）：营收=OA 本月已交付转未税，人工成本按上月镜像×工作日比例估算；月结同步后自动覆盖 */
  provisional?: boolean | null;
  /** 预估口径说明 */
  provisionalNote?: string | null;
}

export interface ProjectProfitProjectOption {
  projectId: number;
  projectName: string;
}

export interface ProjectProfitLineOption {
  businessLineId: number;
  businessLineName: string;
  projects: ProjectProfitProjectOption[];
}

export interface ProjectProfitReport {
  year: number;
  /** 镜像已同步月份 YYYY-MM 升序 */
  availableMonths: string[];
  lastSyncedAt: string | null;
  lineOptions: ProjectProfitLineOption[];
  blocks: ProjectProfitBlock[];
}

export interface ProjectProfitAllocation {
  id: number;
  yearMonth: string;
  businessLineId: number;
  /** 分配目标：project/sales/line_other */
  targetType: string;
  /** 主项目ID；0=非项目目标（销售/业务线/项目集/精准单行） */
  projectId: number;
  /** revenue/sms/direct/platform_fee/compensation/outsourcing/software_gift/hours/cost */
  costType: string;
  /** 分配数量（金额：元；hours：人月） */
  amount: number;
  note: string | null;
  createdBy: number | null;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface ProjectProfitLineAlignment {
  businessLineId: number;
  businessLineName: string;
  revenueResidual: number | null;
  costResidual: number | null;
  hoursResidual: number | null;
  aligned: boolean;
}

export interface ProjectProfitMonthSyncResult {
  yearMonth: string;
  /** 该月已完结：工时/成本未重拉，仅刷新利润镜像 */
  monthClosed: boolean;
  /** 该月镜像全零（工时系统未出报）：合计行为 0，报表已按预估口径展示，对齐差额仅供参考 */
  mirrorZero: boolean;
  logs: WorktimeSyncLog[];
  lines: ProjectProfitLineAlignment[];
}

/** 差额明细下钻（type=revenue 用 revenue 系字段与 revenueRows；type=labor 用 mirror/labor 系字段与 laborRows） */
export interface ProjectProfitDetail {
  yearMonth: string;
  businessLineId: number;
  businessLineName: string;
  type: "revenue" | "labor";
  /** 镜像营收（财报未税） */
  mirrorRevenue: number | null;
  /** OA 已交付未税合计（计入本线项目行） */
  oaDeliveredExTax: number | null;
  /** 本线 revenue 手动分配合计 */
  revenueAllocated: number | null;
  /** 差额 = 镜像 − OA 已交付 − 手动分配 */
  revenueGap: number | null;
  revenueRows: ProjectProfitRevenueRow[] | null;
  mirrorHours: number | null;
  mirrorLaborCost: number | null;
  hoursAllocated: number | null;
  costAllocated: number | null;
  laborRows: ProjectProfitLaborRow[] | null;
  /** 差额原因诊断（后端逐列生成） */
  reasons: ProjectProfitReason[] | null;
}

export interface ProjectProfitReason {
  /** revenue/hours/cost/… */
  costType: string;
  level: "info" | "warning" | "success";
  text: string;
}

export interface ProjectProfitRevenueRow {
  contractNo: string | null;
  contractName: string | null;
  customer: string | null;
  deliveryDate: string | null;
  /** 应收金额（含税） */
  receivableAmount: number | null;
  /** 折算未税 */
  exTaxAmount: number | null;
  contractBizLineId: number | null;
  contractBizLineName: string | null;
  rootProjectId: number | null;
  rootProjectName: string | null;
  rootLineId: number | null;
  rootLineName: string | null;
  /** 是否计入本线项目行；false=记到别线/无法归桶（差额来源线索） */
  counted: boolean;
}

export interface ProjectProfitLaborRow {
  workType: string | null;
  salesKind: string | null;
  projectNameRaw: string | null;
  projectId: number | null;
  /** 归并后的根项目名/销售/其他事项/未匹配项目 */
  rootProjectName: string | null;
  employeeCount: number | null;
  hours: number | null;
  costAmount: number | null;
}


export type MeetingStatus =
  | "UPLOADED"
  | "TRANSCRIBING"
  | "SUMMARIZING"
  | "DRAFT"
  | "CONFIRMED"
  | "FAILED";

export interface MeetingSegment {
  seq: number;
  startMs: number;
  endMs: number;
  speaker: string;
  text: string;
  edited?: boolean;
}

export interface MeetingSpeaker {
  speakerLabel: string;
  displayName?: string | null;
  mappedUserId?: number | null;
}

export interface MeetingSummarySection {
  title: string;
  content: string;
  startMs: number | null;
  endMs: number | null;
  segmentRefs: number[];
}

export interface MeetingSpeakerPoint {
  speaker: string;
  points: string[];
  segmentRefs: number[];
}

export interface MeetingEvidenceItem {
  content: string;
  severity?: string | null;
  /** 服务端从转写段渲染的原文摘录 */
  excerpt?: string | null;
  startMs?: number | null;
  segmentRefs?: number[];
}

export interface MeetingSummary {
  summary: string;
  keywords?: string[];
  sections?: MeetingSummarySection[];
  speakerPoints?: MeetingSpeakerPoint[];
  decisions: MeetingEvidenceItem[];
  risks: MeetingEvidenceItem[];
}

export type MeetingTodoStatus = "DRAFT" | "CREATED" | "DISMISSED";

export interface UserTodo {
  id: number;
  assigneeId: number;
  actorId?: number | null;
  sourceType: string;
  sourceId: number;
  mentionToken: string;
  title: string;
  excerpt?: string | null;
  link?: string | null;
  sourceDate?: string | null;
  status: "OPEN" | "DONE" | string;
  createdAt?: string;
  completedAt?: string | null;
}

export interface MeetingTodo {
  id: number;
  title: string;
  description?: string | null;
  assigneeHint?: string | null;
  dueText?: string | null;
  dueDate?: string | null;
  sourceSegmentSeq?: number | null;
  sourceStartMs?: number | null;
  sourceEndMs?: number | null;
  sourceExcerpt?: string | null;
  status: MeetingTodoStatus;
  actionType?: "TASK" | "ISSUE" | null;
  targetId?: number | null;
  targetTitle?: string | null;
}

export interface MeetingListItem {
  id: number;
  title: string;
  meetingDate: string;
  durationSeconds?: number | null;
  status: MeetingStatus;
  generationError?: string | null;
}

export interface MeetingList {
  records: MeetingListItem[];
  total: number;
  size: number;
  current: number;
  pages?: number;
}

export interface MeetingDetail extends MeetingListItem {
  projectId?: number | null;
  generationModel?: string | null;
  /** 转写段（校正稿优先），seq 从 1 起 */
  segments: MeetingSegment[];
  speakers: MeetingSpeaker[];
  summary?: MeetingSummary | null;
  todos: MeetingTodo[];
}

export interface MeetingStatusSnapshot {
  status: MeetingStatus;
  generationError?: string | null;
}

export interface MeetingTodoUpdatePayload {
  title?: string;
  description?: string;
  dueText?: string;
  dueDate?: string | null;
  dismiss?: boolean;
}

export interface MeetingTodoConvertPayload {
  actionType: "TASK" | "ISSUE";
  requirementId?: number;
  assigneeId?: number;
  severity?: string;
  taskType?: string;
}

/** 日程来源：本地会议 / 企微日程（企微「会议」品类授权无法获取，故不接入）。 */
export type ScheduleEventSource = "MEETING" | "WECOM_SCHEDULE";

/**
 * 统一日历事件（本地会议 + 企微日程合并流）。
 * start/end 为墙上时间字符串（yyyy-MM-dd HH:mm:ss），禁用 new Date 直接解析。
 */
export interface ScheduleEvent {
  /** "meeting:12" / "schedule:xxx@2026-09-01 09:30:00" / "wemeeting:yyy" */
  id: string;
  source: ScheduleEventSource;
  title: string;
  start: string;
  end: string;
  /** 本地会议只有日期粒度 → true */
  allDay: boolean;
  location?: string | null;
  /** 本地会议为 null */
  organizer?: string | null;
  calendarName?: string | null;
  participants: string[];
  /** 本地会议状态（UPLOADED/TRANSCRIBING/...） */
  status?: MeetingStatus | null;
  /** 本地会议 id → 可跳会议详情 */
  meetingId?: number | null;
  scheduleId?: string | null;
  /** 线上会议号（企微日程内嵌会议） */
  meetingCode?: string | null;
  /** 入会链接 */
  meetingLink?: string | null;
  /** 周期日程的展开场次 */
  recurring: boolean;
  description?: string | null;
}

/** 日程聚合响应；hints 为企微侧提示（未授权/窗口越界），可能内嵌 markdown 链接。 */
export interface ScheduleEventsResponse {
  events: ScheduleEvent[];
  hints: string[];
  /** 闭区间（按天） */
  rangeStart: string;
  rangeEnd: string;
}

/** 致远 OA 网页会话授权状态（REST 被网关拦截时的取数通道）。 */
export interface OaSessionStatus {
  authorized: boolean;
  hint: string;
}

/** 自助授权用的登录验证码：图片 base64（PNG）+ 一次性 challengeId，约 5 分钟过期。 */
export interface OaCaptchaChallenge {
  challengeId: string;
  imageBase64: string;
  expireAt: number;
}

/** OA 待办/已办事项：REST 与网页会话通道返回同一结构。 */
export interface OaAffair {
  id: string;
  subject: string;
  senderName?: string;
  createDate?: string;
  appName?: string;
  state?: string;
  flowId?: string;
  linkUrl?: string;
}

export type OaAffairAction = "approve" | "reject";

/** 批量审批逐项结果（逐项执行，单项失败不影响其余）。 */
export interface OaBatchApproveResult {
  affairId: string;
  success: boolean;
  result?: string;
}

export class ApiRequestError extends Error {
  status: number;
  code?: number;

  constructor(message: string, status: number, code?: number) {
    super(message);
    this.name = "ApiRequestError";
    this.status = status;
    this.code = code;
  }
}

type Envelope<T> = { code: number; message?: string; data: T };

const isEnvelope = <T>(value: unknown): value is Envelope<T> =>
  Boolean(
    value && typeof value === "object" && "code" in value && "data" in value
  );

/** 错误响应优先取 message；不依赖 data 字段是否存在（网关/旧版错误体可能没有 data）。 */
const payloadMessage = (value: unknown) => {
  if (!value || typeof value !== "object" || !("message" in value)) {
    return undefined;
  }
  const message = (value as { message?: unknown }).message;
  return typeof message === "string" && message.trim() ? message : undefined;
};

const getStoredUser = (): CurrentUser | null => {
  if (!localStorage.getItem("token")) return null;
  try {
    const raw = localStorage.getItem("user");
    return raw ? (JSON.parse(raw) as CurrentUser) : null;
  } catch {
    return null;
  }
};

const clearAuthAndRedirect = () => {
  clearStoredAuth();
  if (window.location.pathname !== "/user/login") {
    window.location.href = buildLoginRedirectUrl(
      window.location.pathname,
      window.location.search
    );
  }
};

async function requestJson<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers);
  if (
    !headers.has("Content-Type") &&
    init?.body &&
    !(init.body instanceof FormData)
  )
    headers.set("Content-Type", "application/json");
  const token = localStorage.getItem("token");
  if (token) headers.set("Authorization", `Bearer ${token}`);

  const response = await fetch(path, { ...init, headers }).catch((error) => {
    if (init?.signal?.aborted && init.signal.reason?.name !== "TimeoutError") {
      throw error;
    }
    throw new ApiRequestError(
      error instanceof Error && (error.name === "AbortError" || error.name === "TimeoutError")
        ? "请求超时，请稍后重试"
        : "网络异常，无法连接服务器，请稍后重试",
      0
    );
  });
  const text = await response.text();
  init?.signal?.throwIfAborted();
  let payload: unknown;
  try {
    payload = text ? JSON.parse(text) : undefined;
  } catch {
    payload = text;
  }

  if (!response.ok) {
    if (response.status === 401) clearAuthAndRedirect();
    throw new ApiRequestError(
      payloadMessage(payload) || fallbackErrorMessage(response.status),
      response.status
    );
  }
  if (isEnvelope<T>(payload)) {
    if (payload.code !== 200) {
      if (payload.code === 401) clearAuthAndRedirect();
      throw new ApiRequestError(
        payload.message || "请求失败",
        response.status,
        payload.code
      );
    }
    return payload.data;
  }
  return payload as T;
}

/** 后端未返回消息体时的兜底文案（例如旧版 403 空响应、网关 502）。 */
const fallbackErrorMessage = (status: number) => {
  if (status === 400) return "请求参数有误，请检查后重试";
  if (status === 401) return "登录已失效，请重新登录";
  if (status === 403) return "当前账号无权执行该操作，请联系管理员开通权限";
  if (status === 404) return "请求的资源不存在";
  if (status === 409) return "操作冲突，请刷新后重试";
  if (status >= 500) return "服务暂时不可用，请稍后重试";
  return `请求失败（${status}）`;
};

/**
 * multipart 上传：用 XHR 只为拿到真实上传进度，解包/报错语义与 requestJson 保持一致。
 * boundary 由浏览器生成，绝不手动设 Content-Type。
 */
function uploadFormDataWithProgress<T>(
  path: string,
  body: FormData,
  onProgress?: (percent: number) => void
): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", path);
    const token = localStorage.getItem("token");
    if (token) xhr.setRequestHeader("Authorization", `Bearer ${token}`);
    xhr.upload.onprogress = (event) => {
      if (onProgress && event.lengthComputable && event.total > 0)
        onProgress(Math.round((event.loaded / event.total) * 100));
    };
    xhr.onerror = () =>
      reject(
        new ApiRequestError("网络异常，无法连接服务器，请稍后重试", 0)
      );
    xhr.onload = () => {
      let payload: unknown;
      try {
        payload = xhr.responseText ? JSON.parse(xhr.responseText) : undefined;
      } catch {
        payload = xhr.responseText;
      }
      if (xhr.status < 200 || xhr.status >= 300) {
        if (xhr.status === 401) clearAuthAndRedirect();
        reject(
          new ApiRequestError(
            payloadMessage(payload) || fallbackErrorMessage(xhr.status),
            xhr.status
          )
        );
        return;
      }
      if (isEnvelope<T>(payload)) {
        if (payload.code !== 200) {
          if (payload.code === 401) clearAuthAndRedirect();
          reject(
            new ApiRequestError(
              payload.message || "请求失败",
              xhr.status,
              payload.code
            )
          );
          return;
        }
        resolve(payload.data);
        return;
      }
      resolve(payload as T);
    };
    xhr.send(body);
  });
}

const query = (params: Record<string, string | number | undefined>) => {
  const search = new URLSearchParams();
  Object.entries(params).forEach(([key, value]) => {
    if (value !== undefined && value !== "") search.set(key, String(value));
  });
  const result = search.toString();
  return result ? `?${result}` : "";
};

export interface SyncTask {
  id: number;
  taskCode: string;
  taskName: string;
  /** OA / WORKTIME / EXCEL */
  sourceSystem: string;
  /** contract / worklog / cost / org / member */
  domain: string;
  cron: string | null;
  enabled: number;
  lastStatus: "running" | "success" | "failed" | null;
  lastRunAt: string | null;
}

export interface DataSyncLog {
  id: number;
  taskCode: string;
  sourceSystem: string;
  domain: string;
  scope: string;
  status: string;
  totalCount: number | null;
  upsertCount: number | null;
  pendingCount: number | null;
  message: string | null;
  triggeredBy: string;
  operatorId: number | null;
  startedAt: string | null;
  finishedAt: string | null;
}

export interface SyncOverviewItem {
  domain: string;
  lastSuccess: DataSyncLog | null;
}

export interface RevenueCell {
  /** 人月 */
  hours: number;
  /** 元 */
  cost: number;
  /** actual=完结实际 / estimate=预估 / mixed=混合 / null=无数据 */
  source: "actual" | "estimate" | "mixed" | null;
  estimateCount?: number | null;
}

export interface RevenueMonthInfo {
  yearMonth: string;
  closed: boolean;
}

export type RevenueRowKind =
  | "project"
  | "line_pool"
  | "sales_specific"
  | "pool"
  | "other"
  | "agg_project"
  | "agg_sales"
  | "simple";

export interface RevenueRow {
  rowKey: string;
  name: string;
  kind: RevenueRowKind;
  projectId?: number | null;
  salesProjectId?: number | null;
  opportunityId?: number | null;
  opportunityName?: string | null;
  /** 累计完结人均成本（元/人月），无完结历史为 null */
  unitPrice?: number | null;
  months: RevenueCell[];
  totals: RevenueCell;
}

export interface RevenueSection {
  type: "project" | "sales";
  rows: RevenueRow[];
}

export interface RevenueLineBlock {
  businessLineId: number;
  businessLineName: string;
  /** full=项目+销售明细行 / aggregate=项目销售两行聚合 / simple=单行汇总 */
  mode: "full" | "aggregate" | "simple";
  sections: RevenueSection[];
  monthTotals: RevenueCell[];
  totals: RevenueCell;
}

export interface RevenueOverview {
  totalHours: number;
  projectHours: number;
  salesHours: number;
  totalCost: number;
  /** 综合单价（元/人月） */
  avgUnitPrice?: number | null;
  closedMonthCount: number;
}

export interface RevenueMatrix {
  year: number;
  months: RevenueMonthInfo[];
  lines: RevenueLineBlock[];
  monthTotals: RevenueCell[];
  grandTotal: RevenueCell;
  overview: RevenueOverview;
}

export interface RevenueEstimateEntry {
  id: number;
  yearMonth: string;
  businessLineId: number;
  projectId?: number | null;
  workType: string;
  salesKind?: string | null;
  salesProjectId?: number | null;
  description: string;
  personMonths: number;
  unitPrice?: number | null;
  amount?: number | null;
  createdAt?: string;
  updatedAt?: string;
}

export interface RevenueWorklogEntry {
  id: number;
  yearMonth: string;
  businessLineName: string;
  businessLineId?: number | null;
  projectNameRaw: string;
  projectId?: number | null;
  workType: string;
  salesKind?: string | null;
  salesProjectId?: number | null;
  employeeNo?: string;
  employeeName?: string;
  department?: string;
  hours: number;
  workNote?: string;
  specialNote?: string;
  tags?: string;
  pending: number;
}

export interface RevenueCostEntry {
  id: number;
  yearMonth: string;
  businessLineName: string;
  businessLineId?: number | null;
  projectNameRaw: string;
  projectId?: number | null;
  workType: string;
  salesKind?: string | null;
  employeeCount?: number | null;
  hours: number;
  costAmount: number;
  personMonthCost?: number | null;
  pending: number;
}

export interface RevenueCellDetail {
  /** 该单元格所属月份是否已完结：完结返回实际明细，未完结返回预估明细 */
  closed: boolean;
  worklogEntries?: RevenueWorklogEntry[];
  costEntries?: RevenueCostEntry[];
  estimates?: RevenueEstimateEntry[];
}

export interface KbDocument {
  id: number;
  title: string;
  sourceType: string;
  sourceRef?: string | null;
  scopeType: string;
  scopeId?: number | null;
  businessLine?: string | null;
  tags?: string | null;
  checksum?: string | null;
  enabled?: number;
  createdBy?: number | null;
  createdAt?: string;
  updatedAt?: string;
}

export interface KbHit {
  id: number;
  documentId: number;
  documentTitle: string;
  heading?: string | null;
  content: string;
  score: number;
}

export interface PasswordChangeStatus {
  total: number;
  flagged: number;
  seedPasswords: number;
}

export interface SeedAccount {
  id: number;
  username: string;
  realName?: string | null;
}

export interface SeedCredential extends SeedAccount {
  password: string;
}

export interface JevStatus {
  ready: boolean;
  model?: string | null;
  reason?: string | null;
}

/** 一次夜间批 / 一次流程实例（对齐 ai_run 表）。 */
export interface AiRunRow {
  id: number;
  runNo?: string | null;
  kind: string;
  sopCode: string;
  sopVersion: number;
  projectId?: number | null;
  ownerUserId: number;
  bizDate: string;
  triggerSource: string;
  status: string;
  epoch: number;
  attempt: number;
  summary?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  createdAt?: string | null;
}

/** SOP 节点执行状态（对齐 ai_run_node 表）。 */
export interface AiRunNodeRow {
  id: number;
  runId: number;
  nodeKey: string;
  seq: number;
  executorKind: string;
  status: string;
  attempt: number;
  maxAttempt: number;
  reworkCount: number;
  errorCode?: string | null;
  errorMessage?: string | null;
  outputJson?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
}

/** 「待我确认」里的一条：闸门或制品。 */
export interface ConfirmationItem {
  type: 'GATE' | 'ARTIFACT';
  id: number;
  projectId?: number | null;
  title: string;
  detail?: string | null;
  risk: 'LOW' | 'MEDIUM' | 'HIGH';
  expectedAttempt?: number | null;
  expectedRework?: number | null;
  createdAt?: string | null;
}

export interface ConfirmationQueue {
  queue: { gates: ConfirmationItem[]; artifacts: ConfirmationItem[] };
  lowRiskCount: number;
}

export interface AiRunDetail {
  run: AiRunRow;
  nodes: AiRunNodeRow[];
  /** 结果未知的工具调用数：可能已经写入业务数据，必须先核对 */
  unknownInvocations?: number;
}

export interface AiCapabilityStat {
  capabilityId: string;
  calls: number;
  okCalls: number;
  failedCalls: number;
  timeouts: number;
  gateDenied: number;
  avgLatencyMs: number;
  successRate: number;
  timeoutRate: number;
  gateDeniedRate: number;
  lastCalledAt?: string | null;
}

export interface AiCapabilityStats {
  days: number;
  since: string;
  totalCalls: number;
  capabilities: AiCapabilityStat[];
}

export interface KbSourceHealth {
  sourceType: string;
  total: number;
  enabled: number;
  disabled: number;
  stale: number;
  lastUpdatedAt?: string | null;
}

export interface KbHealth {
  total: number;
  enabled: number;
  disabled: number;
  stale: number;
  duplicates: number;
  lastUpdatedAt?: string | null;
  staleDays: number;
  sources: KbSourceHealth[];
}

export interface KbImportResult {
  imported: number;
  skipped: number;
  failures: string[];
  message: string;
}

export const superworkApi = {
  login(username: string, password: string) {
    return requestJson<LoginResponse>("/api/auth/login", {
      method: "POST",
      body: JSON.stringify({ username, password }),
    });
  },
  getCurrentUser() {
    return Promise.resolve(getStoredUser());
  },
  getRequirements(
    params: {
      page?: number;
      size?: number;
      status?: string;
      priority?: string;
      title?: string;
    } = {}
  ) {
    return requestJson<RequirementList>(`/api/requirements${query(params)}`);
  },
  getRequirementById(id: number | string) {
    return requestJson<Requirement>(
      `/api/requirements/${encodeURIComponent(String(id))}`
    );
  },
  createRequirement(payload: Record<string, unknown>) {
    return requestJson<Requirement>("/api/requirements", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateRequirement(id: number | string, payload: Record<string, unknown>) {
    return requestJson<Requirement>(
      `/api/requirements/${encodeURIComponent(String(id))}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  deleteRequirement(id: number | string) {
    return requestJson<void>(
      `/api/requirements/${encodeURIComponent(String(id))}`,
      { method: "DELETE" }
    );
  },
  executeRequirementStageAction(id: number | string, action: string) {
    return requestJson<Requirement>(
      `/api/requirements/${encodeURIComponent(String(id))}/stage-actions`,
      { method: "POST", body: JSON.stringify({ action }) }
    );
  },
  getRequirementEvaluation(requirementId: number | string) {
    return requestJson<Record<string, unknown> | null>(
      `/api/requirement-evaluations/by-requirement/${requirementId}`
    );
  },
  submitRequirementEvaluation(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      "/api/requirement-evaluations",
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  submitBuDecision(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/bu-decisions", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  getRequirementConfirmation(requirementId: number | string) {
    return requestJson<Record<string, unknown> | null>(
      `/api/requirement-confirmations/${requirementId}`
    );
  },
  createRequirementConfirmation(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      "/api/requirement-confirmations",
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  getRequirementDelivery(requirementId: number | string) {
    return requestJson<Record<string, unknown> | null>(
      `/api/requirement-deliveries/${requirementId}`
    );
  },
  createRequirementDelivery(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/requirement-deliveries", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  acceptRequirementDelivery(
    requirementId: number | string,
    payload: Record<string, unknown>
  ) {
    return requestJson<Record<string, unknown>>(
      `/api/requirement-deliveries/${requirementId}/accept`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  getDesignWorkLogs(requirementId: number | string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/design-work-logs/requirement/${requirementId}`
    );
  },
  getRequirementDesignPlan(requirementId: number) {
    return requestJson<RequirementDesignPlan>(`/api/design-work-logs/requirement/${requirementId}/plan`);
  },
  saveRequirementDesignPlan(requirementId: number, version: string, changes: RequirementPlanChange[]) {
    return requestJson<RequirementDesignPlan>(`/api/design-work-logs/requirement/${requirementId}/plan`, {
      method: "PUT", body: JSON.stringify({ version, changes }),
    });
  },
  createDesignWorkLog(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/design-work-logs", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateDesignWorkLog(id: number | string, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(`/api/design-work-logs/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteDesignWorkLog(id: number | string) {
    return requestJson<void>(`/api/design-work-logs/${id}`, {
      method: "DELETE",
    });
  },
  getRequirementTasks(requirementId: number | string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/tasks/requirement/${requirementId}`
    );
  },
  getTaskOverview(
    params: {
      projectId?: number;
      assigneeId?: number;
      status?: string;
      keyword?: string;
    } = {}
  ) {
    return requestJson<OverviewResponse>(`/api/tasks/overview${query(params)}`);
  },
  getTask(id: number | string) {
    return requestJson<Record<string, unknown>>(`/api/tasks/${id}`);
  },
  createTask(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/tasks", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateTask(id: number | string, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(`/api/tasks/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  getDefectOverview(
    params: {
      page?: number;
      size?: number;
      projectId?: number;
      assigneeId?: number;
      normalizedStatus?: string;
      priority?: string;
      keyword?: string;
    } = {}
  ) {
    return requestJson<OverviewResponse>(
      `/api/defects/overview${query(params)}`
    );
  },
  getBusinessLines(
    params: {
      page?: number;
      size?: number;
      name?: string;
      status?: number;
    } = {}
  ) {
    return requestJson<BusinessLinePage>(`/api/business-lines${query(params)}`);
  },
  createBusinessLine(
    payload: Pick<BusinessLine, "name" | "status"> & { description?: string }
  ) {
    return requestJson<BusinessLine>("/api/business-lines", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateBusinessLine(
    id: number,
    payload: Pick<BusinessLine, "name" | "status"> & { description?: string }
  ) {
    return requestJson<BusinessLine>(`/api/business-lines/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteBusinessLine(id: number) {
    return requestJson<void>(`/api/business-lines/${id}`, { method: "DELETE" });
  },
  getProjectTree(businessLineId?: number) {
    return requestJson<ProjectTreeNode[]>(
      `/api/projects/tree${query({ businessLineId })}`
    );
  },
  getProjects(
    params: {
      page?: number;
      size?: number;
      businessLineId?: number;
      name?: string;
      status?: number;
    } = {}
  ) {
    return requestJson<{
      records: ProjectRecord[];
      total: number;
      current: number;
      size: number;
    }>(`/api/projects${query(params)}`);
  },
  changePassword(oldPassword: string, newPassword: string) {
    return requestJson<void>(`/api/auth/change-password`, {
      method: "POST",
      body: JSON.stringify({ oldPassword, newPassword }),
    });
  },
  getPasswordChangeStatus() {
    return requestJson<PasswordChangeStatus>(`/api/users/security/password-change-status`);
  },
  getSeedPasswordAccounts() {
    return requestJson<SeedAccount[]>(`/api/users/security/seed-passwords`);
  },
  resetSeedPasswords() {
    return requestJson<SeedCredential[]>(`/api/users/security/seed-passwords/reset`, {
      method: "POST",
    });
  },
  resetUserPassword(id: number) {
    return requestJson<{ password: string }>(`/api/users/${id}/reset-password`, {
      method: "POST",
    });
  },
  getUsers(params: { page?: number; size?: number } = {}) {
    return requestJson<{
      records: UserRecord[];
      total: number;
      current: number;
      size: number;
    }>(`/api/users${query(params)}`);
  },
  getUserById(id: number) {
    return requestJson<UserRecord>(`/api/users/${id}`);
  },
  createUser(payload: {
    username: string;
    password: string;
    realName: string;
    email?: string;
    phone?: string;
    role: string;
  }) {
    return requestJson<UserRecord>("/api/users", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateUser(
    id: number,
    payload: Partial<{
      username: string;
      password: string;
      realName: string;
      email: string;
      phone: string;
      role: string;
    }>
  ) {
    return requestJson<UserRecord>(`/api/users/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteUser(id: number) {
    return requestJson<void>(`/api/users/${id}`, { method: "DELETE" });
  },
  getMenus() {
    return requestJson<MenuRecord[]>("/api/system/menus");
  },
  createMenu(payload: {
    parentId?: number | null;
    name: string;
    icon?: string;
    path?: string;
    component?: string;
    sortOrder?: number;
    visible?: number;
    status?: number;
  }) {
    return requestJson<MenuRecord>("/api/system/menus", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateMenu(
    id: number,
    payload: {
      parentId?: number | null;
      name: string;
      icon?: string;
      path?: string;
      component?: string;
      sortOrder?: number;
      visible?: number;
      status?: number;
    },
  ) {
    return requestJson<void>(`/api/system/menus/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteMenu(id: number) {
    return requestJson<void>(`/api/system/menus/${id}`, { method: "DELETE" });
  },
  reorderMenus(parentId: number, menuIds: number[]) {
    return requestJson<void>("/api/system/menus/reorder", {
      method: "PUT",
      body: JSON.stringify({ parentId, menuIds }),
    });
  },
  getPermissions() {
    return requestJson<PermissionRecord[]>("/api/system/permissions");
  },
  getMyMenus() {
    return requestJson<{ paths: string[]; managedPaths: string[] }>("/api/auth/my-menus");
  },
  getMyMenuTree() {
    return requestJson<MenuTreeNode[]>("/api/auth/my-menu-tree");
  },
  getRoles() {
    return requestJson<RoleRecord[]>("/api/system/roles");
  },
  createRole(payload: {
    code: string;
    name: string;
    description?: string;
    status?: number;
  }) {
    return requestJson<RoleRecord>("/api/system/roles", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateRole(
    id: number,
    payload: { name: string; description?: string; status?: number }
  ) {
    return requestJson<void>(`/api/system/roles/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteRole(id: number) {
    return requestJson<void>(`/api/system/roles/${id}`, { method: "DELETE" });
  },
  getRoleAuthorization(id: number) {
    return requestJson<RoleAuthorization>(
      `/api/system/roles/${id}/authorization`
    );
  },
  assignRoleAuthorization(
    id: number,
    menuIds: number[],
    permissionIds: number[],
    dataScope?: string,
    dataScopeValue?: string
  ) {
    return requestJson<void>("/api/system/roles/authorization/assign", {
      method: "POST",
      body: JSON.stringify({
        roleId: id,
        menuIds,
        permissionIds,
        dataScope,
        dataScopeValue,
      }),
    });
  },
  getWorkflowConfigs() {
    return requestJson<WorkflowConfig[]>("/api/workflow-configs");
  },
  getWorkflowStatusOptions() {
    return requestJson<Record<string, string[]>>(
      "/api/workflow-configs/meta/status-options"
    );
  },
  createWorkflowConfig(payload: Omit<WorkflowConfig, "id">) {
    return requestJson<WorkflowConfig>("/api/workflow-configs", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateWorkflowConfig(id: number, payload: Omit<WorkflowConfig, "id">) {
    return requestJson<WorkflowConfig>(`/api/workflow-configs/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteWorkflowConfig(id: number) {
    return requestJson<void>(`/api/workflow-configs/${id}`, {
      method: "DELETE",
    });
  },
  getAiConnectors() {
    return requestJson<AiConnectorView[]>("/api/connectors");
  },
  getConnectorStatuses() {
    return requestJson<AiConnectorStatus[]>("/api/connectors/status");
  },
  createAiConnector(payload: AiConnectorSavePayload) {
    return requestJson<AiConnectorView>("/api/connectors", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateAiConnector(id: number, payload: AiConnectorSavePayload) {
    return requestJson<AiConnectorView>(`/api/connectors/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteAiConnector(id: number) {
    return requestJson<void>(`/api/connectors/${id}`, { method: "DELETE" });
  },
  testAiConnector(id: number) {
    return requestJson<AiConnectorView>(`/api/connectors/${id}/test`, {
      method: "POST",
    });
  },
  /** 机器人通道（wecom-cli）授权状态。 */
  getWecomCliStatus() {
    return requestJson<WecomCliStatus>("/api/wecom-cli/status");
  },
  /** 用连接器已保存的 Bot ID + Secret 执行无人值守授权。 */
  authorizeWecomCli() {
    return requestJson<WecomCliAuthorizeResult>("/api/wecom-cli/authorize", {
      method: "POST",
    });
  },
  /** 获取扫码授权二维码（base64 PNG，5 分钟有效）。 */
  createWecomCliQrcode() {
    return requestJson<WecomCliQrSession>("/api/wecom-cli/auth/qrcode", {
      method: "POST",
    });
  },
  /** 轮询扫码授权结果。 */
  pollWecomCliAuth(sessionId: string) {
    return requestJson<WecomCliQrPollResult>(
      `/api/wecom-cli/auth/poll${query({ sessionId })}`
    );
  },
  /** 品类授权矩阵；refresh=true 触发一次实时体检。 */
  getWecomCliCapabilities(refresh = false) {
    return requestJson<WecomCliCapability[]>(
      `/api/wecom-cli/capabilities${query({
        refresh: refresh ? "true" : undefined,
      })}`
    );
  },
  getAiModels() {
    return requestJson<AiModelView[]>("/api/ai/models");
  },
  createAiModel(payload: AiModelSavePayload) {
    return requestJson<AiModelView>("/api/ai/models", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateAiModel(id: number, payload: AiModelSavePayload) {
    return requestJson<AiModelView>(`/api/ai/models/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteAiModel(id: number) {
    return requestJson<void>(`/api/ai/models/${id}`, { method: "DELETE" });
  },
  fetchRemoteAiModels(payload: AiModelRemoteListPayload) {
    return requestJson<string[]>("/api/ai/models/remote-models", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  testAiModel(id: number) {
    return requestJson<AiModelTestResult>(`/api/ai/models/${id}/test`, {
      method: "POST",
    });
  },
  testAiModelDraft(payload: AiModelTestPayload) {
    return requestJson<AiModelTestResult>("/api/ai/models/test", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  getTodos(params: { status?: string; userId?: number; user?: string } = {}) {
    return requestJson<UserTodo[]>(
      `/api/todos${query({
        status: params.status,
        userIdFilter: params.userId,
        user: params.user,
      })}`
    );
  },
  completeTodo(id: number) {
    return requestJson<UserTodo>(`/api/todos/${id}/complete`, { method: "POST" });
  },
  getAiNotices() {
    return requestJson<AiNotice[]>('/api/ai/notices');
  },
  getAiNoticeUnreadCount() {
    return requestJson<{ count: number }>('/api/ai/notices/unread-count');
  },
  markAiNoticeRead(kind: string, date: string) {
    return requestJson<void>('/api/ai/notices/read', { method: 'POST', body: JSON.stringify({ kind, date }) });
  },
  getAiAgentModels() {
    return requestJson<AiAgentModelOption[]>("/api/ai-agent/models");
  },
  /** 助手可用模型选项：登录即可读，普通成员不再因 system:config:edit 被 403。 */
  getAssistantModels() {
    return requestJson<AiAgentModelOption[]>("/api/ai/assistant/models");
  },
  getAiAgentConnectors() {
    return requestJson<AiConnectorStatus[]>("/api/ai-agent/connectors");
  },
  getAiAgentUsage() {
    return requestJson<AiAgentUsageSummary>("/api/ai-agent/usage");
  },
  getJevStatus() {
    return requestJson<JevStatus>("/api/ai-agent/jev/status");
  },
  /** 运行面：最近 50 条 run，可按项目/状态过滤。 */
  listAiRuns(params: {
    projectId?: number;
    status?: string;
    kind?: string;
    bizDate?: string;
  } = {}, signal?: AbortSignal) {
    const query = new URLSearchParams();
    if (params.projectId) query.set("projectId", String(params.projectId));
    if (params.status) query.set("status", params.status);
    if (params.kind) query.set("kind", params.kind);
    if (params.bizDate) query.set("bizDate", params.bizDate);
    const suffix = query.toString() ? `?${query.toString()}` : "";
    return requestJson<AiRunRow[]>(`/api/ai-runs${suffix}`, { signal });
  },
  /** 运行面：run 详情（含节点）。 */
  getAiRun(id: number, signal?: AbortSignal) {
    return requestJson<AiRunDetail>(`/api/ai-runs/${id}`, { signal });
  },
  /** 待我确认：节点闸门 + 制品评审合流成一个队列。 */
  getConfirmations() {
    return requestJson<ConfirmationQueue>("/api/ai-confirmations");
  },
  /** 批量通过/打回：逐条独立生效，返回值里带每一条失败原因。 */
  batchConfirm(body: {
    artifactIds?: number[];
    gates?: { id: number; expectedAttempt: number; expectedRework: number }[];
    approve: boolean;
    reason?: string;
  }) {
    return requestJson<{ approved: number; failures: string[] }>(
      "/api/ai-confirmations/batch",
      { method: "POST", body: JSON.stringify(body) },
    );
  },
  /** 手动触发一次夜间批（幂等：同一天同项目重复触发拿回同一条）。 */
  triggerAiRun(body: { userId: number; projectId: number; bizDate?: string }) {
    return requestJson<AiRunRow>("/api/ai-runs", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },
  /** 导出本人会话为 Markdown 文本；由前端转 Blob 下载，鉴权仍走请求头。 */
  exportAiAgentSession(id: number) {
    return requestJson<string>(`/api/ai-agent/sessions/${id}/export`);
  },
  /** 我的晨报；date 传 YYYY-MM-DD，缺省按今天取。 */
  getMyBriefs(date?: string, signal?: AbortSignal) {
    return requestJson<AiBrief[]>(`/api/ai-briefs${query({ date })}`, { signal });
  },
  /** 待我评审的制品（他人产出的）；评审队列传 status=IN_REVIEW。 */
  getMyReviews(status?: string) {
    return requestJson<AiArtifact[]>(
      `/api/ai-artifacts/my-reviews${query({ status })}`
    );
  },
  /** 评审裁决：approve=false 时必须带原因。 */
  decideArtifact(id: number, approve: boolean, reason?: string) {
    return requestJson<AiArtifact>(`/api/ai-artifacts/${id}/decide`, {
      method: "POST",
      body: JSON.stringify({ approve, reason }),
    });
  },
  /** 采纳已通过的制品：APPROVED → APPLIED，并回写一条项目事实。 */
  applyArtifact(id: number) {
    return requestJson<AiArtifact>(`/api/ai-artifacts/${id}/apply`, {
      method: "POST",
    });
  },
  getAiProactiveSuggestions() {
    return requestJson<AiProactiveSuggestion[]>("/api/ai-agent/proactive");
  },
  getAiProactiveStats(days = 30) {
    return requestJson<AiProactiveStats>(
      `/api/ai-agent/proactive/stats?days=${days}`
    );
  },
  acceptAiProactive(id: number) {
    return requestJson<void>(`/api/ai-agent/proactive/${id}/accept`, {
      method: "POST",
    });
  },
  dismissAiProactive(id: number) {
    return requestJson<void>(`/api/ai-agent/proactive/${id}/dismiss`, {
      method: "POST",
    });
  },
  pushAiProactive() {
    return requestJson<{ status: string; reason?: string | null }>(
      "/api/ai-agent/proactive/push",
      { method: "POST" }
    );
  },
  getAiAgentSessions() {
    return requestJson<AiAgentSessionSummary[]>("/api/ai-agent/sessions");
  },
  createAiAgentSession(
    payload: { title?: string; provider?: string; model?: string } = {}
  ) {
    return requestJson<AiAgentSession>("/api/ai-agent/sessions", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  getAiAgentSession(id: number) {
    return requestJson<AiAgentSession>(`/api/ai-agent/sessions/${id}`);
  },
  deleteAiAgentSession(id: number) {
    return requestJson<void>(`/api/ai-agent/sessions/${id}`, {
      method: "DELETE",
    });
  },
  uploadAiAgentAttachment(sessionId: number, file: File, signal?: AbortSignal) {
    const body = new FormData();
    body.append("file", file);
    return requestJson<AiAgentAttachmentItem>(
      `/api/ai-agent/sessions/${sessionId}/attachments`,
      { method: "POST", body, signal }
    );
  },
  getAiAgentAttachments(sessionId: number) {
    return requestJson<AiAgentAttachmentItem[]>(
      `/api/ai-agent/sessions/${sessionId}/attachments`
    );
  },
  async streamAiAgentRun(
    sessionId: number,
    content: string,
    onEvent: (event: AiAgentStreamEvent) => void,
    signal?: AbortSignal,
    attachmentIds?: number[],
    pageContext?: string
  ) {
    const headers = new Headers({ "Content-Type": "application/json" });
    const token = localStorage.getItem("token");
    if (token) headers.set("Authorization", `Bearer ${token}`);
    const response = await fetch(`/api/ai-agent/sessions/${sessionId}/messages`, {
      method: "POST",
      headers,
      body: JSON.stringify({
        content,
        ...(attachmentIds?.length ? { attachmentIds } : {}),
        ...(pageContext ? { pageContext } : {}),
      }),
      signal,
    });
    if (!response.ok)
      throw new ApiRequestError("AI 助手暂时无法处理这条消息", response.status);
    if (!response.body)
      throw new ApiRequestError("当前浏览器不支持流式响应", 0);
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    const dispatch = (block: string) => {
      const lines = block.split(/\r?\n/);
      const event = lines.find((line) => line.startsWith("event:"))?.slice(6).trim();
      const data = lines
        .filter((line) => line.startsWith("data:"))
        .map((line) => line.slice(5).replace(/^ /, ""))
        .join("\n");
      if (!data) return;

      let payload: unknown;
      try {
        payload = JSON.parse(data);
      } catch {
        if (event === "error") onEvent({ type: "error" });
        else if (!event || event === "message") {
          onEvent({ type: "message_delta", delta: { type: "text_delta", text: data } });
        }
        return;
      }
      const fields = typeof payload === "object" && payload !== null && !Array.isArray(payload)
        ? payload as Record<string, unknown>
        : {};
      const type = event && event !== "message" ? event : fields.type;
      if (typeof type === "string") onEvent({ ...fields, type });
    };
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let boundary = /\r?\n\r?\n/.exec(buffer);
      while (boundary) {
        dispatch(buffer.slice(0, boundary.index));
        buffer = buffer.slice(boundary.index + boundary[0].length);
        boundary = /\r?\n\r?\n/.exec(buffer);
      }
    }
    // SSE 只在空行时派发。连接结束时尚未完整分隔的内容不能确认本轮结束。
  },
  getEmailAccount() {
    return requestJson<EmailAccount>("/api/emails/account");
  },
  saveEmailAccount(payload: { emailAddress: string; appPassword: string }) {
    return requestJson<EmailAccount>("/api/emails/account", {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  testEmailAccount() {
    return requestJson<{ success: boolean; message: string }>(
      "/api/emails/account/test",
      { method: "POST" }
    );
  },
  removeEmailAccount() {
    return requestJson<void>("/api/emails/account", { method: "DELETE" });
  },
  getEmailMessages(
    params: {
      page?: number;
      size?: number;
      date?: string;
      keyword?: string;
      projectId?: number;
      ungrouped?: boolean;
      senderDomain?: string;
    } = {}
  ) {
    return requestJson<EmailMessagePage>(
      `/api/emails/messages${query({
        ...params,
        ungrouped: params.ungrouped ? "true" : undefined,
      } as Record<string, string | number | undefined>)}`
    );
  },
  getEmailMessage(id: number) {
    return requestJson<EmailMessageDetail>(`/api/emails/messages/${id}`);
  },
  getEmailDigest(date: string) {
    return requestJson<EmailDailyDigest>(
      `/api/emails/digests?date=${encodeURIComponent(date)}`
    );
  },
  regenerateEmailDigest(date: string) {
    return requestJson<EmailDailyDigest>(
      `/api/emails/digests/${encodeURIComponent(date)}/regenerate`,
      { method: "POST" }
    );
  },
  startEmailSync() {
    return requestJson<EmailSyncStatus>("/api/emails/sync", { method: "POST" });
  },
  getEmailSyncStatus() {
    return requestJson<EmailSyncStatus>("/api/emails/sync/status");
  },
  getEmailProjectGroups() {
    return requestJson<EmailProjectGroup[]>("/api/emails/project-groups");
  },
  getEmailSenderCompanyGroups() {
    return requestJson<EmailSenderCompanyGroup[]>(
      "/api/emails/sender-company-groups"
    );
  },
  getEmailWeComMapping() {
    return requestJson<EmailWeComMapping>("/api/emails/wecom-mapping");
  },
  saveEmailWeComMapping(weComUserId: string, enabled = true) {
    return requestJson<EmailWeComMapping>("/api/emails/wecom-mapping", {
      method: "PUT",
      body: JSON.stringify({ weComUserId, enabled }),
    });
  },
  getEmailInterpretation(id: number) {
    return requestJson<EmailInterpretation>(
      `/api/emails/messages/${id}/interpretation`
    );
  },
  generateEmailInterpretation(id: number) {
    return requestJson<EmailInterpretation>(
      `/api/emails/messages/${id}/interpretation`,
      { method: "POST" }
    );
  },
  startEmailGrouping(regroupAll = false) {
    return requestJson<EmailGroupingJobStatus>(
      `/api/emails/grouping?regroupAll=${regroupAll}`,
      { method: "POST" }
    );
  },
  getEmailGroupingStatus() {
    return requestJson<EmailGroupingJobStatus>("/api/emails/grouping/status");
  },
  assignEmailProject(id: number, projectId: number) {
    return requestJson<void>(`/api/emails/messages/${id}/project`, {
      method: "PUT",
      body: JSON.stringify({ projectId }),
    });
  },
  convertEmailItem(payload: {
    messageId: number;
    itemKind: string;
    itemTitle: string;
    actionType: "TASK" | "ISSUE" | "KEY_MATTER";
    requirementId?: number;
    assigneeId?: number;
    severity?: string;
    projectId?: number;
  }) {
    return requestJson<EmailConvertResult>("/api/emails/actions/convert", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  getEmailActions(messageId: number) {
    return requestJson<EmailActionLink[]>(`/api/emails/actions/${messageId}`);
  },
  replyEmail(messageId: number, bodyText: string, subject?: string) {
    return requestJson<EmailReplyResult>(
      `/api/emails/messages/${messageId}/reply`,
      { method: "POST", body: JSON.stringify({ bodyText, subject }) }
    );
  },
  feedbackEmailDigest(date: string, feedback: "USEFUL" | "USELESS") {
    return requestJson<EmailDailyDigest>(
      `/api/emails/digests/${encodeURIComponent(date)}/feedback`,
      { method: "POST", body: JSON.stringify({ feedback }) }
    );
  },
  getEmailValueMetrics() {
    return requestJson<EmailValueMetrics>("/api/emails/metrics");
  },
  getStatistics() {
    return requestJson<Record<string, unknown>>("/api/bu-dashboard");
  },
  getBuDashboard<T = Record<string, unknown>>(
    params: {
      startDate?: string;
      endDate?: string;
      planWindowWorkdays?: number;
    } = {}
  ) {
    return requestJson<T>(`/api/bu-dashboard${query(params)}`);
  },
  createBuDirection(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/bu-directions", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateBuDirection(id: number | string, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(`/api/bu-directions/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteBuDirection(id: number | string) {
    return requestJson<void>(`/api/bu-directions/${id}`, { method: "DELETE" });
  },
  getYunxiaoStatus<T = Record<string, unknown>>() {
    return requestJson<T>("/api/yunxiao/status");
  },
  getYunxiaoAnalysis<T = Record<string, unknown>>() {
    return requestJson<T>("/api/yunxiao/analysis");
  },
  getYunxiaoProjectMappings() {
    return requestJson<Record<string, unknown>[]>(
      "/api/yunxiao/project-mappings"
    );
  },
  getYunxiaoProjects() {
    return requestJson<Record<string, unknown>[]>("/api/yunxiao/projects");
  },
  getYunxiaoMembers() {
    return requestJson<Record<string, unknown>[]>("/api/yunxiao/members");
  },
  saveYunxiaoProjectMapping(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      "/api/yunxiao/project-mappings",
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  deleteYunxiaoProjectMapping(id: number | string) {
    return requestJson<void>(`/api/yunxiao/project-mappings/${id}`, {
      method: "DELETE",
    });
  },
  getYunxiaoUserMappings() {
    return requestJson<Record<string, unknown>[]>("/api/yunxiao/user-mappings");
  },
  saveYunxiaoUserMapping(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/yunxiao/user-mappings", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  deleteYunxiaoUserMapping(id: number | string) {
    return requestJson<void>(`/api/yunxiao/user-mappings/${id}`, {
      method: "DELETE",
    });
  },
  syncYunxiao() {
    return requestJson<string[]>("/api/yunxiao/sync", { method: "POST" });
  },
  getKeyMatterAccess() {
    return requestJson<Record<string, unknown>>("/api/key-matters/access");
  },
  getMyKeyMatterDeadlineReminders() {
    return requestJson<KeyMatterDeadlineReminderResponse>(
      "/api/key-matters/my-deadline-reminders"
    );
  },
  getKeyMatters(
    params: {
      keyword?: string;
      status?: string;
      statuses?: string[];
      priority?: string;
      ownerId?: number;
      projectId?: number;
      sortBy?: string;
      sortDir?: "asc" | "desc";
    } = {}
  ) {
    const { statuses, ...rest } = params;
    const merged = {
      ...rest,
      ...(statuses && statuses.length > 0 ? { status: statuses.join(",") } : {}),
    };
    return requestJson<Record<string, unknown>[]>(
      `/api/key-matters${query(merged)}`
    );
  },
  getKeyMatterReminderConfig() {
    return requestJson<{
      enabled: boolean;
      webhookConfigured: boolean;
      remindHour: number;
      mentionParticipants: boolean;
      recentLogs: Array<{
        id: number;
        keyMatterId: number;
        matterTitle: string;
        reminderType: "ONE_DAY_BEFORE" | "DUE_TODAY" | string;
        targetDate: string;
        status: "SENT" | "FAILED" | string;
        mentionedTargets?: string;
        errorMessage?: string;
        sentAt: string;
      }>;
    }>("/api/key-matters/reminder-config");
  },
  saveKeyMatterReminderConfig(payload: {
    enabled?: boolean;
    webhookUrl?: string;
    remindHour?: number;
    mentionParticipants?: boolean;
  }) {
    return requestJson<Record<string, unknown>>(
      "/api/key-matters/reminder-config",
      {
        method: "PUT",
        body: JSON.stringify(payload),
      }
    );
  },
  testKeyMatterReminderWebhook(webhookUrl?: string) {
    return requestJson<void>("/api/key-matters/reminder-config/test", {
      method: "POST",
      body: JSON.stringify(webhookUrl ? { webhookUrl } : {}),
    });
  },
  triggerKeyMatterReminderNow() {
    return requestJson<{
      matched: number;
      sent: number;
      skipped: number;
      failed: number;
    }>("/api/key-matters/reminder-config/trigger", {
      method: "POST",
    });
  },
  getKeyMatter(id: number) {
    return requestJson<Record<string, unknown>>(`/api/key-matters/${id}`);
  },
  getKeyMatterMeeting(weekStartDate: string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/key-matters/meeting?weekStartDate=${encodeURIComponent(
        weekStartDate
      )}`
    );
  },
  createKeyMatter(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/key-matters", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateKeyMatter(id: number, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(`/api/key-matters/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteKeyMatter(id: number, reason?: string) {
    const suffix = reason?.trim()
      ? `?reason=${encodeURIComponent(reason.trim())}`
      : "";
    return requestJson<void>(`/api/key-matters/${id}${suffix}`, {
      method: "DELETE",
    });
  },
  getDeletedKeyMatters() {
    return requestJson<
      Array<{
        id: number;
        title: string;
        projectName?: string;
        ownerName?: string;
        createdBy?: number;
        createdByName?: string;
        deletedBy?: number;
        deletedByName?: string;
        deletedAt: string;
        deleteReason?: string;
        priority?: string;
        status?: string;
        progress?: number;
        plannedCompletionDate?: string;
        weeklyUpdateCount: number;
      }>
    >("/api/key-matters/deleted");
  },
  upsertKeyMatterWeeklyUpdate(
    id: number,
    weekStartDate: string,
    payload: Record<string, unknown>
  ) {
    return requestJson<Record<string, unknown>>(
      `/api/key-matters/${id}/weekly-updates/${weekStartDate}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  deleteKeyMatterWeeklyUpdate(id: number, weekStartDate: string) {
    return requestJson<void>(
      `/api/key-matters/${id}/weekly-updates/${weekStartDate}`,
      { method: "DELETE" }
    );
  },
  getKpiReport(year: number) {
    return requestJson<Record<string, unknown>>(`/api/kpi/report?year=${year}`);
  },
  runKpiSnapshot(weekEndDate?: string) {
    return requestJson<unknown>(
      `/api/kpi/snapshot/run${
        weekEndDate ? `?weekEndDate=${weekEndDate}` : ""
      }`,
      { method: "POST" }
    );
  },
  getKpiTargets(year: number) {
    return requestJson<Record<string, unknown>[]>(
      `/api/kpi/targets?year=${year}`
    );
  },
  getKpiAlertRules() {
    return requestJson<Record<string, unknown>[]>("/api/kpi/alert-rules");
  },
  saveKpiTarget(payload: {
    year: number;
    reportGroup: string;
    revenueTarget: number;
    profitTarget: number;
    remark?: string;
  }) {
    return requestJson<Record<string, unknown>>("/api/kpi/targets", {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  saveKpiNote(
    id: number,
    payload: {
      deviationReason: string;
      isAbnormal: number | null;
      countermeasure?: string;
    }
  ) {
    return requestJson<Record<string, unknown>>(`/api/kpi/notes/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  saveKpiAlertRule(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/kpi/alert-rules", {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  getWorktimeStatus() {
    return requestJson<Record<string, unknown>>("/api/worktime/status");
  },
  /** 一键同步工时系统：合同明细 + 工时/成本 + 业务线利润月报（month=YYYY-MM 可强制某月） */
  syncWorktime(month?: string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/worktime/sync${month ? `?month=${month}` : ""}`,
      { method: "POST" }
    );
  },
  getWorktimeSyncLogs(syncType?: string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/worktime/sync/logs${
        syncType ? `?syncType=${encodeURIComponent(syncType)}` : ""
      }`
    );
  },
  // ==================== 数据集成中心（统一同步 /api/sync） ====================
  listSyncTasks() {
    return requestJson<SyncTask[]>("/api/sync/tasks");
  },
  updateSyncTask(
    taskCode: string,
    payload: { cron?: string | null; enabled?: boolean }
  ) {
    return requestJson<SyncTask>(`/api/sync/tasks/${taskCode}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  runSyncTask(taskCode: string, scope?: string) {
    return requestJson<DataSyncLog[]>(`/api/sync/tasks/${taskCode}/run`, {
      method: "POST",
      body: JSON.stringify(scope ? { scope } : {}),
    });
  },
  getSyncLogs(params?: { domain?: string; status?: string; taskCode?: string }) {
    return requestJson<DataSyncLog[]>(
      `/api/sync/logs${query({
        domain: params?.domain,
        status: params?.status,
        taskCode: params?.taskCode,
      })}`
    );
  },
  getSyncOverview() {
    return requestJson<SyncOverviewItem[]>("/api/sync/overview");
  },
  async downloadKpiReport(year: number) {
    const response = await fetch(`/api/kpi/report/export?year=${year}`, {
      headers: localStorage.getItem("token")
        ? { Authorization: `Bearer ${localStorage.getItem("token")}` }
        : {},
    });
    if (!response.ok)
      throw new ApiRequestError(
        `导出失败（${response.status}）`,
        response.status
      );
    const blob = await response.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = `KPI周报-${year}.xlsx`;
    link.click();
    URL.revokeObjectURL(url);
  },
  getRevenueMatrix(year: number) {
    return requestJson<RevenueMatrix>(`/api/revenue/matrix?year=${year}`);
  },
  getRevenueImportBatches(importType?: string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/revenue/imports${
        importType ? `?importType=${encodeURIComponent(importType)}` : ""
      }`
    );
  },
  getRevenueEstimates(yearMonth?: string) {
    return requestJson<Record<string, unknown>[]>(
      `/api/revenue/estimates${
        yearMonth ? `?yearMonth=${encodeURIComponent(yearMonth)}` : ""
      }`
    );
  },
  createRevenueEstimate(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/revenue/estimates", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateRevenueEstimate(id: number, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      `/api/revenue/estimates/${id}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  deleteRevenueEstimate(id: number) {
    return requestJson<void>(`/api/revenue/estimates/${id}`, {
      method: "DELETE",
    });
  },
  getRevenuePending() {
    return requestJson<{
      worklog: Record<string, unknown>[];
      cost: Record<string, unknown>[];
    }>("/api/revenue/pending");
  },
  getRevenueSalesProjects() {
    return requestJson<Record<string, unknown>[]>(
      "/api/revenue/sales-projects"
    );
  },
  getRevenueOpportunityOptions() {
    return requestJson<Record<string, unknown>[]>(
      "/api/revenue/opportunity-options"
    );
  },
  closeRevenueMonth(yearMonth: string) {
    return requestJson<void>(`/api/revenue/months/${yearMonth}/close`, {
      method: "POST",
    });
  },
  reopenRevenueMonth(yearMonth: string) {
    return requestJson<void>(`/api/revenue/months/${yearMonth}/reopen`, {
      method: "POST",
    });
  },
  getRevenueCellDetail(
    yearMonth: string,
    businessLineId: number,
    rowKey: string
  ) {
    return requestJson<RevenueCellDetail>(
      `/api/revenue/cell-detail?yearMonth=${encodeURIComponent(
        yearMonth
      )}&businessLineId=${businessLineId}&rowKey=${encodeURIComponent(rowKey)}`
    );
  },
  resolveRevenuePending(
    type: "worklog" | "cost",
    id: number,
    businessLineId: number,
    projectId?: number
  ) {
    return requestJson<void>(`/api/revenue/pending/${type}/${id}/resolve`, {
      method: "POST",
      body: JSON.stringify({ businessLineId, projectId: projectId ?? null }),
    });
  },
  bindRevenueSalesProject(id: number, opportunityId: number | null) {
    return requestJson<void>(`/api/revenue/sales-projects/${id}`, {
      method: "PUT",
      body: JSON.stringify({ opportunityId }),
    });
  },
  importRevenueWorklog(file: File, yearMonth: string) {
    const body = new FormData();
    body.append("file", file);
    return requestJson<Record<string, unknown>>(
      `/api/revenue/import/worklog?yearMonth=${encodeURIComponent(yearMonth)}`,
      { method: "POST", body }
    );
  },
  importRevenueCost(file: File) {
    const body = new FormData();
    body.append("file", file);
    return requestJson<Record<string, unknown>>("/api/revenue/import/cost", {
      method: "POST",
      body,
    });
  },
  createRevenueWorklogEntry(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      "/api/revenue/worklog-entries",
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  updateRevenueWorklogEntry(id: number, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      `/api/revenue/worklog-entries/${id}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  deleteRevenueWorklogEntry(id: number) {
    return requestJson<void>(`/api/revenue/worklog-entries/${id}`, {
      method: "DELETE",
    });
  },
  createRevenueCostEntry(payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>("/api/revenue/cost-entries", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateRevenueCostEntry(id: number, payload: Record<string, unknown>) {
    return requestJson<Record<string, unknown>>(
      `/api/revenue/cost-entries/${id}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  deleteRevenueCostEntry(id: number) {
    return requestJson<void>(`/api/revenue/cost-entries/${id}`, {
      method: "DELETE",
    });
  },
  importDeliveryContracts(file: File) {
    const body = new FormData();
    body.append("file", file);
    return requestJson<Record<string, unknown>>(
      "/api/revenue/contracts/import",
      { method: "POST", body }
    );
  },
  getPendingDeliveryContracts() {
    return requestJson<Record<string, unknown>[]>(
      "/api/revenue/contracts/pending"
    );
  },
  resolvePendingDeliveryContract(
    id: number,
    projectId?: number | null,
    businessLineId?: number | null
  ) {
    return requestJson<void>(`/api/revenue/contracts/pending/${id}/resolve`, {
      method: "POST",
      body: JSON.stringify({
        projectId: projectId ?? null,
        businessLineId: businessLineId ?? null,
      }),
    });
  },
  getDeliveryContractBatches() {
    return requestJson<Record<string, unknown>[]>(
      "/api/revenue/contracts/batches"
    );
  },
  getMappedDeliveryContracts(year: number) {
    return requestJson<Record<string, unknown>[]>(
      `/api/revenue/contracts/mapped?year=${year}`
    );
  },
  updateDeliveryContractMapping(id: number, payload: Record<string, unknown>) {
    return requestJson<void>(`/api/revenue/contracts/${id}/mapping`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  createProject(
    payload: Omit<ProjectRecord, "id" | "fullPath" | "createdAt" | "updatedAt">
  ) {
    return requestJson<ProjectRecord>("/api/projects", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateProject(
    id: number,
    payload: Omit<ProjectRecord, "id" | "fullPath" | "createdAt" | "updatedAt">
  ) {
    return requestJson<ProjectRecord>(`/api/projects/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteProject(id: number) {
    return requestJson<void>(`/api/projects/${id}`, { method: "DELETE" });
  },
  getProjectMembers(projectId: number) {
    return requestJson<ProjectMember[]>(
      `/api/project-members/by-project?projectId=${projectId}`
    );
  },
  addProjectMember(payload: {
    projectId: number;
    userId: number;
    role?: string;
  }) {
    return requestJson<ProjectMember>("/api/project-members", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  removeProjectMember(projectId: number, userId: number) {
    return requestJson<void>(
      `/api/project-members?projectId=${projectId}&userId=${userId}`,
      { method: "DELETE" }
    );
  },
  /** 项目下全部仓库绑定（含停用）；权限 project:view。 */
  listProjectGitRepos(projectId: number) {
    return requestJson<ProjectGitRepo[]>(`/api/projects/${projectId}/git-repos`);
  },
  /** 新增（payload.id 为空）或更新（payload.id 非空）；权限 project:manage。 */
  saveProjectGitRepo(
    projectId: number,
    payload: ProjectGitRepoSavePayload
  ) {
    return requestJson<ProjectGitRepo>(
      `/api/projects/${projectId}/git-repos`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  /** 解绑；权限 project:manage。 */
  deleteProjectGitRepo(projectId: number, id: number) {
    return requestJson<void>(
      `/api/projects/${projectId}/git-repos/${id}`,
      { method: "DELETE" }
    );
  },
  // ==================== 项目事实投递箱（文件 / 说明 / 聊天） ====================
  /**
   * 项目事实列表。types 可选：**不传 = 后端返回该项目全部可见来源**（制品证据回查走这条）；
   * 只有投递箱这类「只看投递物」的场景才显式传 types，空数组等同于不传。
   * 权限：需登录 + 该项目成员 / 项目负责人 / 管理角色，否则后端返回 403；
   * 返回前按可见性过滤（OWNER 仅投递人本人，PRIVATE_COMPANY 仅管理者）。
   */
  listProjectFacts(
    projectId: number,
    params: { types?: ProjectFactSourceType[]; limit?: number } = {}
  ) {
    return requestJson<ProjectFact[]>(
      `/api/projects/${projectId}/facts${query({
        types: params.types?.length ? params.types.join(",") : undefined,
        limit: params.limit,
      })}`
    );
  },
  /** 按凭证号回查当前用户可见的一条事实；404/403 不返回他人内容。 */
  getProjectFact(projectId: number, factId: number) {
    return requestJson<ProjectFact>(
      `/api/projects/${projectId}/facts/${factId}`
    );
  },
  /**
   * 项目事实汇总：各来源条数 / 总量 / 低质 / 最近 24h / 未归类 / 本周是否 0 新增。
   * 权限同 listProjectFacts：非该项目成员 403。
   */
  getProjectFactsSummary(projectId: number) {
    return requestJson<ProjectFactsSummary>(
      `/api/projects/${projectId}/facts/summary`
    );
  },
  /**
     * 拖一个文件进事实层；multipart 由浏览器自己定 boundary。
     * visibility 不传（undefined）= 请求体里**不出现** visibility 字段，
     * 由后端 FactVisibilityPolicy 走默认策略（文件名命中敏感关键词 → OWNER，其余 PROJECT）。
     */
    uploadProjectFactFile(
      projectId: number,
      payload: {
      file: File;
      note?: string;
      /** 显式选了才发；传 undefined 让后端决定默认可见性 */
      visibility?: ProjectFactVisibility;
      /** 真实上传进度（0-100），供上传列表画进度条 */
      onProgress?: (percent: number) => void;
    }
  ) {
    const body = new FormData();
    body.append("file", payload.file);
    if (payload.note) body.append("note", payload.note);
    // 只有显式选了可见性才 append；没选就不发这个字段，后端按文件名决定默认值
    // （命中敏感关键词 → OWNER），否则敏感文件会默认向全体项目成员公开。
    if (payload.visibility) body.append("visibility", payload.visibility);
    return uploadFormDataWithProgress<ProjectFact>(
      `/api/projects/${projectId}/facts/files`,
      body,
      payload.onProgress
    );
  },
  /** 通过受授权的文件下载入口取回投递箱原文。 */
  async downloadProjectFile(fileId: number, filename?: string) {
    const headers = new Headers();
    const token = localStorage.getItem("token");
    if (token) headers.set("Authorization", `Bearer ${token}`);
    const response = await fetch(`/api/ai-files/${fileId}/content`, { headers });
    if (!response.ok) {
      if (response.status === 401) clearAuthAndRedirect();
      throw new ApiRequestError(
        fallbackErrorMessage(response.status),
        response.status
      );
    }
    const blob = await response.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = filename || `file-${fileId}`;
    link.click();
    URL.revokeObjectURL(url);
  },
  /**
     * 写一条补充说明进事实层。
     * visibility 不传 = JSON 里不写这个 key，默认策略交给后端。
     */
    addProjectFactNote(
      projectId: number,
      payload: {
        title: string;
        body: string;
        /** 显式选了才发；传 undefined 让后端决定默认可见性 */
      visibility?: ProjectFactVisibility;
      }
    ) {
      return requestJson<ProjectFact>(
        `/api/projects/${projectId}/facts/notes`,
        {
          method: "POST",
          // 显式拼 body：undefined 时整条 key 不出现，后端才会走默认策略。
          body: JSON.stringify({
            title: payload.title,
            body: payload.body,
            ...(payload.visibility ? { visibility: payload.visibility } : {}),
          }),
      }
      );
    },
  /**
   * 贴一段聊天记录（企微/微信导出）进事实层。
   * visibility 不传 = JSON 里不写这个 key，默认策略交给后端。
   */
  ingestProjectChat(
    projectId: number,
    payload: {
      messages: ProjectFactChatMessage[];
      /** 显式选了才发；传 undefined 让后端决定默认可见性 */
      visibility?: ProjectFactVisibility;
    }
  ) {
    return requestJson<ProjectFact>(
      `/api/projects/${projectId}/facts/chat`,
      {
        method: "POST",
        // 显式拼 body：undefined 时整条 key 不出现，后端才会走默认策略。
        body: JSON.stringify({
          messages: payload.messages,
          ...(payload.visibility ? { visibility: payload.visibility } : {}),
        }),
      }
    );
  },
  getCustomerContacts(
    params: {
      page?: number;
      size?: number;
      projectId?: number;
      name?: string;
      isActive?: number;
    } = {}
  ) {
    return requestJson<{
      records: CustomerContact[];
      total: number;
      current: number;
      size: number;
    }>(`/api/customer-contacts${query(params)}`);
  },
  createCustomerContact(
    payload: Omit<CustomerContact, "id" | "createdAt" | "updatedAt">
  ) {
    return requestJson<CustomerContact>("/api/customer-contacts", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateCustomerContact(
    id: number,
    payload: Omit<CustomerContact, "id" | "createdAt" | "updatedAt">
  ) {
    return requestJson<CustomerContact>(`/api/customer-contacts/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteCustomerContact(id: number) {
    return requestJson<void>(`/api/customer-contacts/${id}`, {
      method: "DELETE",
    });
  },
  getSalesOpportunities(
    params: {
      keyword?: string;
      type?: string;
      status?: string;
      owner?: string;
      businessLine?: string;
    } = {}
  ) {
    return requestJson<SalesOpportunity[]>(
      `/api/sales-opportunities${query(params)}`
    );
  },
  createSalesOpportunity(payload: Omit<SalesOpportunity, "id" | "createdAt">) {
    return requestJson<SalesOpportunity>("/api/sales-opportunities", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateSalesOpportunity(
    id: number,
    payload: Omit<SalesOpportunity, "id" | "createdAt">
  ) {
    return requestJson<SalesOpportunity>(`/api/sales-opportunities/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteSalesOpportunity(id: number) {
    return requestJson<void>(`/api/sales-opportunities/${id}`, {
      method: "DELETE",
    });
  },
  getSalesOpportunityFollowUps(id: number) {
    return requestJson<SalesOpportunityFollowUp[]>(
      `/api/sales-opportunities/${id}/follow-ups`
    );
  },
  createSalesOpportunityFollowUp(
    id: number,
    payload: Omit<
      SalesOpportunityFollowUp,
      "id" | "opportunityId" | "createdAt"
    >
  ) {
    return requestJson<SalesOpportunityFollowUp>(
      `/api/sales-opportunities/${id}/follow-ups`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  getOpportunityFollowupPrompts(id: number) {
    return requestJson<OpportunityFollowupPrompt[]>(
      `/api/opportunities/${id}/followup-prompts`
    );
  },
  /** AI 教练历史建议：新的在前，取 [0] 即最新一次生成结果 */
  getOpportunityCoach(id: number) {
    return requestJson<OpportunityCoach[]>(`/api/opportunities/${id}/coach`);
  },
  /**
   * 触发生成：返回新建的那一行（PENDING/GENERATING）。
   * 无可用模型时后端 400，message 里带「模型管理」字样，直接展示给用户。
   */
  generateOpportunityCoach(id: number) {
    return requestJson<OpportunityCoach>(`/api/opportunities/${id}/coach`, {
      method: "POST",
    });
  },
  /** 采纳第 actionIndex 条「下一步动作」：后端写入跟进记录并返回该记录 */
  adoptOpportunityCoachAction(
    id: number,
    coachId: number,
    actionIndex: number
  ) {
    return requestJson<SalesOpportunityFollowUp>(
      `/api/opportunities/${id}/coach/${coachId}/adopt`,
      { method: "POST", body: JSON.stringify({ actionIndex }) }
    );
  },
  /** 粘贴企微回复原文：后端解析出概率/下次跟进时间，但仍需人工确认才入账 */
  pasteOpportunityFollowupReply(id: number, text: string) {
    return requestJson<OpportunityFollowupPrompt>(
      `/api/opportunities/${id}/followup-replies`,
      { method: "POST", body: JSON.stringify({ text }) }
    );
  },
  /** 确认入账：确认后商机的成交概率/下次跟进时间才会变 */
  confirmOpportunityFollowupPrompt(
    id: number,
    promptId: number,
    operatorUserId?: number
  ) {
    return requestJson<SalesOpportunityFollowUp>(
      `/api/opportunities/${id}/followup-drafts/${promptId}/confirm${query({
        operatorUserId,
      })}`,
      { method: "POST" }
    );
  },
  ignoreOpportunityFollowupPrompt(id: number, promptId: number) {
    return requestJson<OpportunityFollowupPrompt>(
      `/api/opportunities/${id}/followup-prompts/${promptId}/ignore`,
      { method: "POST" }
    );
  },
  getSalesOpportunitySupportWorklogs(id: number) {
    return requestJson<SalesOpportunitySupportWorklog[]>(
      `/api/sales-opportunities/${id}/support-worklogs`
    );
  },
  createSalesOpportunitySupportWorklog(
    id: number,
    payload: Omit<
      SalesOpportunitySupportWorklog,
      "id" | "opportunityId" | "createdAt"
    >
  ) {
    return requestJson<SalesOpportunitySupportWorklog>(
      `/api/sales-opportunities/${id}/support-worklogs`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  getOpportunityQuotations(id: number) {
    return requestJson<QuotationListVO[]>(
      `/api/sales-opportunities/${id}/quotations`
    );
  },
  getKnowledgeDocuments(limit = 50) {
    return requestJson<KbDocument[]>(`/api/knowledge/documents?limit=${limit}`);
  },
  getKnowledgeHealth() {
    return requestJson<KbHealth>(`/api/knowledge/health`);
  },
  deleteKnowledgeDocument(id: number) {
    return requestJson<void>(`/api/knowledge/documents/${id}`, { method: "DELETE" });
  },
  getAiCapabilityStats(days = 7) {
    return requestJson<AiCapabilityStats>(`/api/ai-capabilities/stats?days=${days}`);
  },
  setKnowledgeDocumentEnabled(id: number, value: boolean) {
    return requestJson<void>(`/api/knowledge/documents/${id}/enabled?value=${value}`, {
      method: "POST",
    });
  },
  createKnowledgeDocument(payload: {
    title: string;
    content: string;
    sourceType?: string;
    scopeType?: string;
    scopeId?: number | null;
    businessLine?: string | null;
    tags?: string | null;
  }) {
    return requestJson<KbDocument>(`/api/knowledge/documents`, {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  importKnowledgeFromYuque(payload: {
    repoId: string;
    scopeType?: string;
    scopeId?: number | null;
    businessLine?: string | null;
  }) {
    return requestJson<KbImportResult>(`/api/knowledge/import/yuque`, {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  searchKnowledge(q: string, limit = 5, projectId?: number) {
    const scope = projectId ? `&projectId=${projectId}` : '';
    return requestJson<KbHit[]>(
      `/api/knowledge/search?q=${encodeURIComponent(q)}&limit=${limit}${scope}`,
    );
  },
  getQuotationPolicies(
    params: { type?: string; taxMode?: string; status?: string } = {}
  ) {
    return requestJson<QuotationPolicy[]>(
      `/api/quotation-policies${query(params)}`
    );
  },
  createQuotationPolicy(
    payload: Pick<QuotationPolicy, "name" | "type" | "taxMode"> & {
      effectiveDate?: string;
      expiryDate?: string;
    }
  ) {
    return requestJson<QuotationPolicy>("/api/quotation-policies", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateQuotationPolicy(
    id: number,
    payload: Pick<QuotationPolicy, "name" | "type" | "taxMode"> & {
      effectiveDate?: string;
      expiryDate?: string;
    }
  ) {
    return requestJson<QuotationPolicy>(`/api/quotation-policies/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  publishQuotationPolicy(id: number) {
    return requestJson<QuotationPolicy>(
      `/api/quotation-policies/${id}/publish`,
      { method: "PUT" }
    );
  },
  archiveQuotationPolicy(id: number) {
    return requestJson<void>(`/api/quotation-policies/${id}/archive`, {
      method: "PUT",
    });
  },
  deleteQuotationPolicy(id: number) {
    return requestJson<void>(`/api/quotation-policies/${id}`, {
      method: "DELETE",
    });
  },
  getQuotationPolicyItems(policyId: number) {
    return requestJson<QuotationPolicyItem[]>(
      `/api/quotation-policies/${policyId}/items`
    );
  },
  addQuotationPolicyItems(
    policyId: number,
    payload: Array<Omit<QuotationPolicyItem, "id" | "policyId">>
  ) {
    return requestJson<void>(`/api/quotation-policies/${policyId}/items`, {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  updateQuotationPolicyItem(
    id: number,
    payload: Omit<QuotationPolicyItem, "id" | "policyId">
  ) {
    return requestJson<void>(`/api/quotation-policies/items/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deleteQuotationPolicyItem(id: number) {
    return requestJson<void>(`/api/quotation-policies/items/${id}`, {
      method: "DELETE",
    });
  },
  getQuotations(
    params: {
      keyword?: string;
      status?: string;
      customerName?: string;
      opportunityId?: number;
      dueSoon?: boolean;
      page?: number;
      size?: number;
    } = {}
  ) {
    const { dueSoon, ...rest } = params;
    return requestJson<QuotationListVO[] | { records?: QuotationListVO[] }>(
      `/api/quotations${query({
        ...rest,
        ...(dueSoon ? { dueSoon: "true" } : {}),
      })}`
    );
  },
  getQuotationDetail(id: number) {
    return requestJson<Quotation>(`/api/quotations/${id}`);
  },
  generateQuotation(payload: QuotationGenerateRequest) {
    return requestJson<Quotation>("/api/quotations/generate", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  previewQuotation(payload: QuotationGenerateRequest & { quotationId?: number }) {
    return requestJson<QuotationPricingResult>("/api/quotations/preview", {
      method: "POST",
      body: JSON.stringify({
        ...payload,
        opportunityId: payload.quotationId ?? payload.opportunityId,
      }),
    });
  },
  updateQuotation(id: number, payload: Record<string, unknown>) {
    return requestJson<Quotation>(`/api/quotations/${id}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  createQuotationVersion(id: number) {
    return requestJson<Quotation>(`/api/quotations/${id}/versions`, {
      method: "POST",
    });
  },
  createQuotationVariant(id: number, name?: string, description?: string) {
    const qs = new URLSearchParams();
    if (name) qs.set("name", name);
    if (description) qs.set("description", description);
    return requestJson<Quotation>(
      `/api/quotations/${id}/variants?${qs.toString()}`,
      { method: "POST" }
    );
  },
  getQuotationVariants(opportunityId: number) {
    return requestJson<QuotationVariant[]>(
      `/api/quotations/variants?opportunityId=${opportunityId}`
    );
  },
  setQuotationPreferred(id: number) {
    return requestJson<void>(`/api/quotations/${id}/preferred`, {
      method: "PUT",
    });
  },
  replaceQuotationBrandScopes(id: number, scopes: QuotationBrandScope[]) {
    return requestJson<void>(`/api/quotations/${id}/brand-scopes`, {
      method: "PUT",
      body: JSON.stringify(scopes),
    });
  },
  getQuotationApprovals(id: number) {
    return requestJson<QuotationApprovalLog[]>(
      `/api/quotations/${id}/approvals`
    );
  },
  requestQuotationDiscount(
    id: number,
    payload: {
      requestedBy?: string;
      requestedDiscount?: number;
      reason?: string;
    }
  ) {
    return requestJson<QuotationDiscountRequest>(
      `/api/quotations/${id}/discount-requests`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  getQuotationDiscountRequests(status?: string) {
    return requestJson<QuotationDiscountRequest[]>(
      `/api/quotations/discount-requests${query(status ? { status } : {})}`
    );
  },
  decideQuotationDiscount(
    requestId: number,
    payload: { status: string; approver?: string; comment?: string }
  ) {
    return requestJson<QuotationDiscountRequest>(
      `/api/quotations/discount-requests/${requestId}`,
      { method: "PUT", body: JSON.stringify(payload) }
    );
  },
  getQuotationTemplates(params: { status?: string } = {}) {
    return requestJson<QuotationTemplate[]>(
      `/api/quotation-templates${query(params)}`
    );
  },
  getQuotationTemplateClauses(id: number) {
    return requestJson<QuotationTemplateClause[]>(
      `/api/quotation-templates/${id}/clauses`
    );
  },
  saveQuotationTemplate(payload: Partial<QuotationTemplate>) {
    const { id, ...rest } = payload;
    return requestJson<QuotationTemplate>(
      id ? `/api/quotation-templates/${id}` : "/api/quotation-templates",
      { method: id ? "PUT" : "POST", body: JSON.stringify(rest) }
    );
  },
  replaceQuotationTemplateClauses(
    id: number,
    clauses: QuotationTemplateClause[]
  ) {
    return requestJson<void>(`/api/quotation-templates/${id}/clauses`, {
      method: "PUT",
      body: JSON.stringify(clauses),
    });
  },
  publishQuotationTemplate(id: number) {
    return requestJson<void>(`/api/quotation-templates/${id}/publish`, {
      method: "PUT",
    });
  },
  deleteQuotationTemplate(id: number) {
    return requestJson<void>(`/api/quotation-templates/${id}`, {
      method: "DELETE",
    });
  },
  previewQuotationTemplate(id: number) {
    return requestJson<Record<string, string[]>>(
      `/api/quotation-templates/${id}/preview`,
      { method: "PUT", body: JSON.stringify({}) }
    );
  },
  forkQuotationPolicy(id: number) {
    return requestJson<QuotationPolicy>(`/api/quotation-policies/${id}/fork`, {
      method: "POST",
    });
  },
  updateQuotationStatus(
    id: number,
    status: string,
    payload: { operator?: string; comment?: string } = {}
  ) {
    return requestJson<void>(`/api/quotations/${id}/status`, {
      method: "PUT",
      body: JSON.stringify({ status, ...payload }),
    });
  },
  deleteQuotation(id: number) {
    return requestJson<void>(`/api/quotations/${id}`, { method: "DELETE" });
  },
  async exportQuotation(id: number) {
    const headers = new Headers();
    const token = localStorage.getItem("token");
    if (token) headers.set("Authorization", `Bearer ${token}`);
    const response = await fetch(`/api/quotations/${id}/export`, { headers });
    if (!response.ok)
      throw new ApiRequestError(
        `导出失败（${response.status}）`,
        response.status
      );
    return response.blob();
  },
  getSystemConfigGroups() {
    return requestJson<SystemConfigGroupSummary[]>("/api/system/configs");
  },
  getSystemConfigGroup(groupCode: string) {
    return requestJson<SystemConfigGroup>(
      `/api/system/configs/${encodeURIComponent(groupCode)}`
    );
  },
  saveSystemConfigGroup(groupCode: string, values: Record<string, string>) {
    return requestJson<SystemConfigGroup>(
      `/api/system/configs/${encodeURIComponent(groupCode)}`,
      { method: "PUT", body: JSON.stringify({ values }) }
    );
  },
  getWeeklyReport(weekStart?: string) {
    return requestJson<WeeklyReportVO>(
      `/api/weekly-reports${
        weekStart ? `?weekStart=${encodeURIComponent(weekStart)}` : ""
      }`
    );
  },
  getWeeklyFacts(weekStart?: string) {
    return requestJson<WeeklyReportFacts>(
      `/api/weekly-reports/facts${
        weekStart ? `?weekStart=${encodeURIComponent(weekStart)}` : ""
      }`
    );
  },
  getWeeklyHistory() {
    return requestJson<WeeklyReportVO[]>("/api/weekly-reports/history");
  },
  saveWeeklyInputs(
    id: number,
    payload: {
      wecomSummary?: string;
      manualNotes?: string;
      generationPrompt?: string;
    }
  ) {
    return requestJson<WeeklyReportVO>(`/api/weekly-reports/${id}/inputs`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  generateWeeklyReport(id: number) {
    return requestJson<WeeklyReportVO>(`/api/weekly-reports/${id}/generate`, {
      method: "POST",
    });
  },
  getWeeklyGenerationModel() {
    return requestJson<WeeklyReportGenerationModel>(
      "/api/weekly-reports/generation-model"
    );
  },
  saveWeeklyContent(
    id: number,
    payload: {
      coreWork?: string;
      kpiSection?: string;
      risks?: string;
      nextWeekPlan?: string;
      minutesMarkdown?: string;
    }
  ) {
    return requestJson<WeeklyReportVO>(`/api/weekly-reports/${id}/content`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  confirmWeeklyReport(id: number) {
    return requestJson<WeeklyReportVO>(`/api/weekly-reports/${id}/confirm`, {
      method: "PUT",
    });
  },
  publishWeeklyYuque(id: number) {
    return requestJson<WeeklyReportVO>(
      `/api/weekly-reports/${id}/publish-yuque`,
      { method: "POST" }
    );
  },
  publishWeeklySheet(id: number) {
    return requestJson<WeeklyReportVO>(
      `/api/weekly-reports/${id}/publish-sheet`,
      { method: "POST" }
    );
  },
  pushWeeklyWecom(id: number) {
    return requestJson<WeeklyReportVO>(`/api/weekly-reports/${id}/push-wecom`, {
      method: "POST",
    });
  },
  getRequirementOverview(
    params: {
      page?: number;
      size?: number;
      businessLineId?: number;
      projectId?: number;
      assigneeId?: number;
      dataSource?: string;
      normalizedStatus?: string;
      statuses?: string;
      type?: string;
      status?: string;
      priority?: string;
      title?: string;
      keyword?: string;
    } = {}
  ) {
    const overviewParams = {
      ...params,
      keyword: params.keyword || params.title,
    };
    delete (overviewParams as Record<string, unknown>).title;
    delete (overviewParams as Record<string, unknown>).status;
    return requestJson<OverviewResponse>(
      `/api/requirements/overview${query(
        overviewParams as Record<string, string | number | undefined>
      )}`
    );
  },
  getCustomerContactPage(
    params: {
      page?: number;
      size?: number;
      projectId?: number;
      name?: string;
      isActive?: number;
    } = {}
  ) {
    return requestJson<Record<string, unknown>>(
      `/api/customer-contacts${query(
        params as Record<string, string | number | undefined>
      )}`
    );
  },
  getQuotationPolicyDetail(id: number) {
    return requestJson<Record<string, unknown>>(
      `/api/quotation-policies/${id}`
    );
  },
  publishPolicy(id: number) {
    return requestJson<Record<string, unknown>>(
      `/api/quotation-policies/${id}/publish`,
      { method: "PUT" }
    );
  },
  archivePolicy(id: number) {
    return requestJson<void>(`/api/quotation-policies/${id}/archive`, {
      method: "PUT",
    });
  },
  getPolicyItems(policyId: number) {
    return requestJson<Record<string, unknown>[]>(
      `/api/quotation-policies/${policyId}/items`
    );
  },
  addPolicyItems(policyId: number, items: Record<string, unknown>[]) {
    return requestJson<void>(`/api/quotation-policies/${policyId}/items`, {
      method: "POST",
      body: JSON.stringify(items),
    });
  },
  updatePolicyItem(itemId: number, payload: Record<string, unknown>) {
    return requestJson<void>(`/api/quotation-policies/items/${itemId}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  deletePolicyItem(itemId: number) {
    return requestJson<void>(`/api/quotation-policies/items/${itemId}`, {
      method: "DELETE",
    });
  },
  getBlProfitReport(year: number) {
    return requestJson<BizLineProfitReport>(`/api/finance/bl-profit?year=${year}`);
  },
  syncBlProfit(body: { year?: number; month?: string }) {
    return requestJson<WorktimeSyncLog[]>("/api/finance/bl-profit/sync", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },
  getBlProfitSyncLogs(limit = 10) {
    return requestJson<WorktimeSyncLog[]>(
      `/api/finance/bl-profit/sync-logs?limit=${limit}`
    );
  },
  getProjectProfitReport(params: {
    year: number;
    months?: number[];
    periods?: string[];
    businessLineIds?: number[];
    categories?: string[];
    projectIds?: number[];
  }) {
    const search = new URLSearchParams();
    search.set("year", String(params.year));
    if (params.months?.length) search.set("months", params.months.join(","));
    if (params.periods?.length) search.set("periods", params.periods.join(","));
    if (params.businessLineIds?.length)
      search.set("businessLineIds", params.businessLineIds.join(","));
    if (params.categories?.length)
      search.set("categories", params.categories.join(","));
    if (params.projectIds?.length)
      search.set("projectIds", params.projectIds.join(","));
    return requestJson<ProjectProfitReport>(
      `/api/finance/project-profit?${search.toString()}`
    );
  },
  syncProjectProfitMonth(yearMonth: string) {
    return requestJson<ProjectProfitMonthSyncResult>(
      "/api/finance/project-profit/sync-month",
      { method: "POST", body: JSON.stringify({ yearMonth }) }
    );
  },
  syncProjectProfit(body: { year?: number; month?: string }) {
    return requestJson<WorktimeSyncLog[]>("/api/finance/project-profit/sync", {
      method: "POST",
      body: JSON.stringify(body),
    });
  },
  getProjectProfitSyncLogs(limit = 10) {
    return requestJson<WorktimeSyncLog[]>(
      `/api/finance/project-profit/sync-logs?limit=${limit}`
    );
  },
  getProjectProfitAllocations(yearMonth: string, businessLineId?: number) {
    return requestJson<ProjectProfitAllocation[]>(
      `/api/finance/project-profit/allocations?yearMonth=${encodeURIComponent(
        yearMonth
      )}${businessLineId != null ? `&businessLineId=${businessLineId}` : ""}`
    );
  },
  saveProjectProfitAllocations(body: {
    yearMonth: string;
    businessLineId: number;
    targets: {
      /** 目标所在业务线：缺省=请求业务线；full 线（云鹿Saas/定制）之间可互相跨线 */
      businessLineId?: number;
      /** project/sales/line_other */
      targetType: string;
      /** 主项目ID；非项目目标传 0 */
      projectId: number;
      items: { costType: string; amount: number; note?: string | null }[];
    }[];
  }) {
    return requestJson<ProjectProfitAllocation[]>(
      "/api/finance/project-profit/allocations/batch",
      { method: "POST", body: JSON.stringify(body) }
    );
  },
  deleteProjectProfitAllocation(id: number) {
    return requestJson<void>(`/api/finance/project-profit/allocations/${id}`, {
      method: "DELETE",
    });
  },
  getProjectProfitRevenueDetail(yearMonth: string, businessLineId: number) {
    return requestJson<ProjectProfitDetail>(
      `/api/finance/project-profit/revenue-detail?yearMonth=${encodeURIComponent(
        yearMonth
      )}&businessLineId=${businessLineId}`
    );
  },
  getProjectProfitLaborDetail(yearMonth: string, businessLineId: number) {
    return requestJson<ProjectProfitDetail>(
      `/api/finance/project-profit/labor-detail?yearMonth=${encodeURIComponent(
        yearMonth
      )}&businessLineId=${businessLineId}`
    );
  },
  getPendingDelivery(year: number) {
    return requestJson<PendingDeliveryReport>(
      `/api/finance/project-profit/pending-delivery?year=${year}`
    );
  },
  confirmPendingDelivery(entryIds: number[]) {
    return requestJson<number>(
      "/api/finance/project-profit/pending-delivery/confirm",
      { method: "POST", body: JSON.stringify({ entryIds }) }
    );
  },
  revokePendingDelivery(entryIds: number[]) {
    return requestJson<number>(
      "/api/finance/project-profit/pending-delivery/revoke",
      { method: "POST", body: JSON.stringify({ entryIds }) }
    );
  },
  getMeetings(
    params: { page?: number; size?: number; status?: MeetingStatus } = {}
  ) {
    return requestJson<MeetingList>(`/api/meetings${query(params)}`);
  },
  getMeeting(id: number) {
    return requestJson<MeetingDetail>(`/api/meetings/${id}`);
  },
  getMeetingStatus(id: number) {
    return requestJson<MeetingStatusSnapshot>(`/api/meetings/${id}/status`);
  },
  uploadMeeting(payload: {
    file: File;
    title: string;
    meetingDate: string;
    projectId?: number;
  }) {
    const body = new FormData();
    body.append("file", payload.file);
    body.append("title", payload.title);
    body.append("meetingDate", payload.meetingDate);
    if (payload.projectId != null)
      body.append("projectId", String(payload.projectId));
    return requestJson<MeetingListItem>("/api/meetings", {
      method: "POST",
      body,
    });
  },
  updateMeetingTranscript(
    id: number,
    segments: Array<{ seq: number; speaker: string; text: string }>
  ) {
    return requestJson<MeetingSegment[]>(`/api/meetings/${id}/transcript`, {
      method: "PUT",
      body: JSON.stringify({ segments }),
    });
  },
  updateMeetingSpeakers(
    id: number,
    speakers: Array<{
      speakerLabel: string;
      displayName?: string | null;
      mappedUserId?: number | null;
    }>
  ) {
    return requestJson<MeetingSpeaker[]>(`/api/meetings/${id}/speakers`, {
      method: "PUT",
      body: JSON.stringify({ speakers }),
    });
  },
  summarizeMeeting(id: number) {
    return requestJson<MeetingStatusSnapshot>(
      `/api/meetings/${id}/summarize`,
      { method: "POST" }
    );
  },
  reprocessMeeting(id: number) {
    return requestJson<MeetingStatusSnapshot>(
      `/api/meetings/${id}/reprocess`,
      { method: "POST" }
    );
  },
  updateMeetingTodo(
    id: number,
    todoId: number,
    payload: MeetingTodoUpdatePayload
  ) {
    return requestJson<MeetingTodo>(`/api/meetings/${id}/todos/${todoId}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    });
  },
  convertMeetingTodo(
    id: number,
    todoId: number,
    payload: MeetingTodoConvertPayload
  ) {
    return requestJson<MeetingTodo>(
      `/api/meetings/${id}/todos/${todoId}/convert`,
      { method: "POST", body: JSON.stringify(payload) }
    );
  },
  confirmMeeting(id: number) {
    return requestJson<MeetingStatusSnapshot>(`/api/meetings/${id}/confirm`, {
      method: "POST",
    });
  },
  deleteMeeting(id: number) {
    return requestJson<void>(`/api/meetings/${id}`, { method: "DELETE" });
  },
  async getMeetingAudioBlob(id: number) {
    const headers = new Headers();
    const token = localStorage.getItem("token");
    if (token) headers.set("Authorization", `Bearer ${token}`);
    const response = await fetch(`/api/meetings/${id}/audio`, { headers });
    if (!response.ok)
      throw new ApiRequestError(
        `音频加载失败（${response.status}）`,
        response.status
      );
    return response.blob();
  },
  // ==================== 日程（本地会议 + 企微日程） ====================
  getScheduleEvents(params: {
    /** 闭区间起始日（yyyy-MM-dd） */
    from: string;
    /** 闭区间结束日（yyyy-MM-dd） */
    to: string;
    sources?: ScheduleEventSource[];
  }) {
    return requestJson<ScheduleEventsResponse>(
      `/api/schedule/events${query({
        from: params.from,
        to: params.to,
        sources: params.sources?.length ? params.sources.join(",") : undefined,
      })}`
    );
  },
  // ==================== 致远 OA 待办（网页会话通道 + 审批） ====================
  getOaSessionStatus() {
    return requestJson<OaSessionStatus>("/api/seeyon-oa/session");
  },
  authorizeOaSession(cookie: string) {
    return requestJson<OaSessionStatus>("/api/seeyon-oa/session", {
      method: "POST",
      body: JSON.stringify({ cookie }),
    });
  },
  /** 自动授权：OA 不强制验证码时直接成功；否则返回 authorized=false 与可读提示。 */
  autoOaLogin() {
    return requestJson<OaSessionStatus>("/api/seeyon-oa/session/auto", {
      method: "POST",
    });
  },
  /** 拉取登录验证码图片（含 challengeId，供账号密码 + 验证码登录使用）。 */
  getOaCaptcha() {
    return requestJson<OaCaptchaChallenge>("/api/seeyon-oa/session/captcha");
  },
  /** 账号密码（连接器配置）+ 验证码登录；challengeId 为空时尝试免验证码登录。 */
  loginOaSession(payload: { challengeId?: string; captcha?: string }) {
    return requestJson<OaSessionStatus>("/api/seeyon-oa/session/login", {
      method: "POST",
      body: JSON.stringify(payload),
    });
  },
  clearOaSession() {
    return requestJson<void>("/api/seeyon-oa/session", { method: "DELETE" });
  },
  getOaPendingAffairs() {
    return requestJson<OaAffair[]>("/api/seeyon-oa/affairs/pending");
  },
  getOaDoneAffairs() {
    return requestJson<OaAffair[]>("/api/seeyon-oa/affairs/done");
  },
  approveOaAffair(affairId: string, action: OaAffairAction) {
    return requestJson<string>(
      `/api/seeyon-oa/affairs/${encodeURIComponent(affairId)}/approve`,
      { method: "POST", body: JSON.stringify({ action }) }
    );
  },
  batchApproveOaAffairs(affairIds: string[], action: OaAffairAction) {
    return requestJson<OaBatchApproveResult[]>(
      "/api/seeyon-oa/affairs/batch-approve",
      { method: "POST", body: JSON.stringify({ affairIds, action }) }
    );
  },
};

export default superworkApi;
