import {
  ArrowRightOutlined,
  InboxOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { Link, useLocation, useModel, useNavigate } from '@umijs/max';
import {
  Alert,
  Button,
  Drawer,
  Input,
  message,
  Modal,
  Skeleton,
  Space,
  Tooltip,
  Typography,
} from 'antd';
import dayjs from 'dayjs';
import {
  type MouseEvent,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import {
  type AiArtifact,
  type AiBrief,
  type AiBriefItem,
  type AiProactiveStats,
  type AiProactiveSuggestion,
  type AiRunRow,
  ApiRequestError,
  type ConfirmationItem,
  type ProjectFact,
  type ProjectFactsSummary,
  type ProjectRecord,
  type QuotationListVO,
  type Requirement,
  type SalesOpportunity,
  superworkApi,
  type WorkItemRecord,
} from '@/services/superwork/api';
import {
  briefFingerprint,
  briefReturnFromState,
  rememberBriefReturn,
  storedBriefReturn,
} from '@/utils/briefReturn';
import { formatShanghaiDate } from '@/utils/format';
import { briefLink } from './briefLinks';
import './style.less';

type Matter = Record<string, unknown>;
type FocusTab = 'matters' | 'opportunities' | 'requirements';
type DotTone = 'danger' | 'warning' | 'success' | 'primary' | 'muted';

type Snapshot = {
  requirements: Requirement[];
  tasks: WorkItemRecord[];
  taskSummary: Record<string, unknown>;
  matters: Matter[];
  opportunities: SalesOpportunity[];
  quotations: QuotationListVO[];
};

const emptySnapshot = (): Snapshot => ({
  requirements: [],
  tasks: [],
  taskSummary: {},
  matters: [],
  opportunities: [],
  quotations: [],
});

const inProgressReq = ['评估中', '设计中', '开发中', '测试中'];
const deliveredReq = ['已上线', '已交付', '已验收'];
const riskMatter = ['有风险', '已阻塞'];
const progressingOpp = ['初步接触', '需求确认', '方案报价', '商务谈判'];
const WEEKDAYS_ZH = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];

const asList = <T,>(value: T[] | { records?: T[] } | undefined): T[] =>
  Array.isArray(value) ? value : value?.records || [];

/** 晨报 content 是 JSON 字符串（{"items":[{title,why,links}]}），坏数据当空处理。 */
const parseBriefItems = (content?: string | null): AiBriefItem[] => {
  if (!content) return [];
  try {
    const parsed = JSON.parse(content) as
      | { items?: AiBriefItem[] }
      | AiBriefItem[];
    const items = Array.isArray(parsed) ? parsed : parsed?.items;
    return Array.isArray(items)
      ? items.filter((item) => Boolean(item?.title))
      : [];
  } catch {
    return [];
  }
};

function briefItemKey(briefId: number, item: AiBriefItem) {
  const links = Array.isArray(item.links)
    ? [
        ...new Set(
          item.links.filter((link): link is string => typeof link === 'string'),
        ),
      ].sort()
    : [];
  return `${briefId}-${briefFingerprint(JSON.stringify([item.title, item.why ?? '', links]))}`;
}

type BriefReadingPosition = {
  key?: string;
  top?: number;
  focused?: HTMLElement;
};

function briefScrollArea(list: HTMLElement): HTMLElement | null {
  return list.closest<HTMLElement>('.ant-pro-layout-content');
}

function currentBriefPosition(
  list: HTMLElement | null,
): BriefReadingPosition | null {
  if (!list) return null;
  const focused =
    document.activeElement instanceof HTMLElement &&
    list.contains(document.activeElement)
      ? document.activeElement
      : undefined;
  const area = briefScrollArea(list)?.getBoundingClientRect();
  const firstVisible = Array.from(
    list.querySelectorAll<HTMLElement>('[data-brief-key]'),
  ).find((entry) => {
    const bounds = entry.getBoundingClientRect();
    return (
      bounds.bottom > (area?.top ?? 0) &&
      bounds.top < (area?.bottom ?? window.innerHeight)
    );
  });
  const entry =
    focused?.closest<HTMLElement>('[data-brief-key]') ?? firstVisible;
  return entry
    ? {
        key: entry.dataset.briefKey,
        top: entry.getBoundingClientRect().top,
        focused,
      }
    : null;
}

type SyncCheckSummary = { state?: string; message?: string };
const parseSyncCheckSummary = (summary?: string | null): SyncCheckSummary => {
  if (!summary) return {};
  try {
    const parsed = JSON.parse(summary) as SyncCheckSummary;
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
};

const isHttpUrl = (url: string) => /^https?:\/\//i.test(url);
const count = (value: unknown) => Number(value || 0);

/** 跨项目相加：一项都没取到就是 null，界面显示占位，不拿 0 冒充。 */
const sumKnown = (values: Array<number | null | undefined>): number | null => {
  const known = values.filter(
    (value): value is number =>
      typeof value === 'number' && Number.isFinite(value),
  );
  return known.length
    ? known.reduce((total, value) => total + value, 0)
    : null;
};

// null 一律渲成占位：统计不到 / 被主动跳过时不能把 0 或 NaN 当成真实数字
const intakeNumber = (value: number | null | undefined) =>
  typeof value === 'number' && Number.isFinite(value) ? value : '—';

/** 未归类 / 已隔离 / 本周 0 新增：跨项目汇总的结果。 */
type IntakeOverview = {
  emails: number | null;
  files: number | null;
  isolated: number | null;
  weekZero: string[];
};
const emptyIntakeOverview = (): IntakeOverview => ({
  emails: null,
  files: null,
  isolated: null,
  weekZero: [],
});

/**
 * hover 提示：把三个口径分开说清——否则容易把「未归类」当项目级去加、
 * 把「隔离」当成服务端能算出来的数字。
 */
const INTAKE_SCOPE_HINT = (
  <div>
    <div>
      邮件 = 我名下还没归属到项目的邮件（用户级口径，跨项目只算一次，不能相加）
    </div>
    <div>待补文件 = 投进来的文件但还没有正文（项目级口径，可以跨项目相加）</div>
    <div>
      隔离 = 文件名命中敏感规则、仅本机可见；服务端不知道条数，有值才显示数字
    </div>
  </div>
);

/** 未归类汇总是跨项目的：要按页拉全，不能只看第 1 页。 */
const INTAKE_PAGE_SIZE = 100;
/** 页数封顶，接口异常返回空页 / total 不对时不会死循环。 */
const INTAKE_MAX_PAGES = 20;
/** 项目数上限：再多就只统计前 500 个，避免一屏打上百次请求。 */
const INTAKE_MAX_PROJECTS = 500;

const reqDotTone = (status?: string): DotTone => {
  if (deliveredReq.includes(status || '')) return 'success';
  if (status === '待上线' || status === '测试中') return 'warning';
  if (status === '已拒绝') return 'danger';
  if (inProgressReq.includes(status || '')) return 'primary';
  return 'muted';
};

const matterDotTone = (status?: string): DotTone => {
  if (status === '已完成') return 'success';
  if (status === '已阻塞') return 'danger';
  if (status === '有风险') return 'warning';
  if (status === '推进中') return 'primary';
  return 'muted';
};

const oppDotTone = (status?: string): DotTone => {
  if (status === '已成交') return 'success';
  if (status === '已流失') return 'danger';
  if (status === '暂停推进') return 'muted';
  if (status === '方案报价' || status === '商务谈判') return 'warning';
  return 'primary';
};

/** 制品类型的中文叫法；后端新增类型时回退原值，不空白。 */
const artifactKindLabel: Record<string, string> = {
  PLAN: '方案',
  PATCH: '补丁',
  FIX_NOTE: '修复说明',
  REVIEW_FIX: '审查意见处理',
  CHECKLIST: '清单',
};

/** 制品状态的中文叫法；未知状态回退原值。 */
const artifactStatusLabel: Record<string, string> = {
  DRAFT: '草稿',
  IN_REVIEW: '待评审',
  APPROVED: '已通过',
  REJECTED: '已驳回',
  APPLIED: '已采纳',
};

const artifactStatusDot: Record<string, DotTone> = {
  IN_REVIEW: 'primary',
  APPROVED: 'success',
  REJECTED: 'danger',
  APPLIED: 'success',
};

/** project_fact 来源类型的中文叫法。 */
const factSourceLabel: Record<string, string> = {
  FILE_UPLOAD: '文件投递',
  NOTE: '人工说明',
  CHAT_EXPORT: '聊天记录',
  ARTIFACT: '夜间制品',
};

/** evidence 是 project_fact.id 的 JSON 数组字符串，坏数据当空处理。 */
const evidenceFactIds = (evidence?: string | null): number[] => {
  if (!evidence) return [];
  try {
    const parsed = JSON.parse(evidence) as unknown;
    if (!Array.isArray(parsed)) return [];
    return parsed
      .map((item) => Number(item))
      .filter((item) => Number.isFinite(item) && item > 0);
  } catch {
    return [];
  }
};

function timeGreeting(name?: string): string {
  if (!name) return '工作台';
  const hour = dayjs().hour();
  if (hour < 12) return `早安，${name}`;
  if (hour < 18) return `下午好，${name}`;
  return `晚上好，${name}`;
}

export default function WorkbenchPage() {
  const { initialState } = useModel('@@initialState');
  const navigate = useNavigate();
  const route = useLocation();
  const [data, setData] = useState<Snapshot>(emptySnapshot);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [focusTab, setFocusTab] = useState<FocusTab>('matters');
  /** 未归类 / 已隔离：只在晨报与交接状态区尾部提示，拉不到就显示占位，不影响别的内容。 */
  const [intake, setIntake] = useState<IntakeOverview>(emptyIntakeOverview);
  const [intakeLoading, setIntakeLoading] = useState(true);
  const [intakeError, setIntakeError] = useState('');
  const [suggestions, setSuggestions] = useState<AiProactiveSuggestion[]>([]);
  const [suggestionStats, setSuggestionStats] = useState<AiProactiveStats>();
  const [briefs, setBriefs] = useState<AiBrief[] | null>(null);
  const briefRequest = useRef<AbortController | null>(null);
  const briefList = useRef<HTMLUListElement | null>(null);
  const briefRefresh = useRef<HTMLButtonElement | HTMLAnchorElement | null>(
    null,
  );
  const readingPosition = useRef<BriefReadingPosition | null>(null);
  const [briefLoading, setBriefLoading] = useState(true);
  const [briefError, setBriefError] = useState('');
  const [syncChecks, setSyncChecks] = useState<AiRunRow[]>([]);
  const [syncLoading, setSyncLoading] = useState(true);
  const [syncError, setSyncError] = useState('');
  /** 工作台已有按页拉取的项目列表，顺手给交接区显示项目名，不额外发请求。 */
  const [projectNames, setProjectNames] = useState<Record<number, string>>({});
  const [reviews, setReviews] = useState<AiArtifact[]>([]);
  const [pendingGates, setPendingGates] = useState<ConfirmationItem[]>([]);
  const [gateError, setGateError] = useState('');
  const [decidingGateId, setDecidingGateId] = useState<number | null>(null);
  const [rejectGateTarget, setRejectGateTarget] = useState<ConfirmationItem | null>(null);
  const [rejectGateReason, setRejectGateReason] = useState('');
  const [approved, setApproved] = useState<AiArtifact[]>([]);
  const [reviewLoading, setReviewLoading] = useState(true);
  const [reviewError, setReviewError] = useState('');
  const [decidingId, setDecidingId] = useState<number | null>(null);
  const [applyingId, setApplyingId] = useState<number | null>(null);
  const [rejectTarget, setRejectTarget] = useState<AiArtifact | null>(null);
  const [rejectReason, setRejectReason] = useState('');
  /** 详情抽屉：待评审与已通过两组合用。 */
  const [detail, setDetail] = useState<AiArtifact | null>(null);
  const [detailFacts, setDetailFacts] = useState<ProjectFact[]>([]);
  const [detailFactLoading, setDetailFactLoading] = useState(false);
  const [detailFactError, setDetailFactError] = useState('');

  const load = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      const [
        requirementResult,
        taskResult,
        matterResult,
        opportunityResult,
        quotationResult,
      ] = await Promise.allSettled([
        superworkApi.getRequirements({ size: 100 }),
        superworkApi.getTaskOverview(),
        superworkApi.getKeyMatters(),
        superworkApi.getSalesOpportunities(),
        superworkApi.getQuotations({ size: 20 }),
      ]);
      const failed = [
        requirementResult,
        taskResult,
        matterResult,
        opportunityResult,
        quotationResult,
      ].filter((item) => item.status === 'rejected');
      setData({
        requirements:
          requirementResult.status === 'fulfilled'
            ? requirementResult.value.records || []
            : [],
        tasks:
          taskResult.status === 'fulfilled'
            ? taskResult.value.tasks || taskResult.value.records || []
            : [],
        taskSummary:
          taskResult.status === 'fulfilled'
            ? taskResult.value.summary || {}
            : {},
        matters:
          matterResult.status === 'fulfilled' ? matterResult.value || [] : [],
        opportunities:
          opportunityResult.status === 'fulfilled'
            ? opportunityResult.value || []
            : [],
        quotations:
          quotationResult.status === 'fulfilled'
            ? asList(quotationResult.value)
            : [],
      });
      if (failed.length === 5) {
        const first = failed[0] as PromiseRejectedResult;
        throw first.reason instanceof Error
          ? first.reason
          : new Error('工作台数据加载失败');
      }
      if (failed.length) {
        setError(`部分模块暂不可用（${failed.length}），已展示其余数据。`);
      }
    } catch (e) {
      setData(emptySnapshot());
      setError(e instanceof Error ? e.message : '工作台数据加载失败');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  /**
   * 未归类 / 已隔离：按「我能看的项目」逐个取事实汇总再加起来。
   * 失败只让这一行显示占位，不弹错，也不拖累晨报和评审卡。
   */
  const loadIntakeOverview = useCallback(async () => {
    setIntakeLoading(true);
    setIntakeError('');
    setProjectNames({});
    try {
      let projects: ProjectRecord[] = [];
      let total = 0;
      let lastPageNo = 0;
      let lastPageFull = false;
      for (let page = 1; page <= INTAKE_MAX_PAGES; page += 1) {
        const chunk = await superworkApi.getProjects({
          page,
          size: INTAKE_PAGE_SIZE,
        });
        const records = chunk?.records || [];
        total = Number(chunk?.total) || total;
        projects = projects.concat(records);
        setProjectNames(
          Object.fromEntries(
            projects.map((project) => [
              project.id,
              project.name || `项目 #${project.id}`,
            ]),
          ),
        );
        lastPageNo = page;
        lastPageFull = records.length >= INTAKE_PAGE_SIZE;
        if (records.length < INTAKE_PAGE_SIZE) break;
        if (total > 0 && projects.length >= total) break;
      }
      const skippedCount = Math.max(
        total > 0
          ? Math.max(0, total - projects.length)
          : lastPageNo === INTAKE_MAX_PAGES && lastPageFull
            ? 1
            : 0,
        Math.max(0, projects.length - INTAKE_MAX_PROJECTS),
      );
      if (projects.length > INTAKE_MAX_PROJECTS) {
        projects = projects.slice(0, INTAKE_MAX_PROJECTS);
        console.warn(
          `[workbench] 未归类汇总只统计前 ${INTAKE_MAX_PROJECTS} 个项目（接口 total=${total || '未知'}），其余 ${skippedCount} 个已跳过`,
        );
      }
      if (!projects.length) {
        setIntake(emptyIntakeOverview());
        setIntakeError(
          skippedCount > 0 ? `还有 ${skippedCount} 个项目未纳入统计` : '',
        );
        return;
      }
      const results = await Promise.allSettled(
        projects.map((project) =>
          superworkApi.getProjectFactsSummary(project.id),
        ),
      );
      const failedCount = results.filter(
        (item) => item.status === 'rejected',
      ).length;
      const summaries = results
        .filter(
          (item): item is PromiseFulfilledResult<ProjectFactsSummary> =>
            item.status === 'fulfilled',
        )
        .map((item) => item.value || {});
      const truncated = summaries.some((item) => item.truncated === true);
      const emailsKnown = summaries.reduce<number | null>(
        (found, item) =>
          found ??
          (typeof item.ungrouped === 'number' && Number.isFinite(item.ungrouped)
            ? item.ungrouped
            : null),
        null,
      );
      const hasFailure = failedCount > 0;
      const hasSkipped = skippedCount > 0;
      const emails = hasSkipped ? null : emailsKnown;
      setIntake({
        emails,
        files:
          hasFailure || hasSkipped
            ? null
            : sumKnown(summaries.map((item) => item.ungroupedFiles)),
        isolated:
          hasFailure || hasSkipped
            ? null
            : summaries.reduce<number | null>(
                (found, item) =>
                  found ??
                  (typeof item.isolated === 'number' ? item.isolated : null),
                null,
              ),
        weekZero: projects
          .filter((project, index) => {
            const result = results[index];
            return (
              result?.status === 'fulfilled' &&
              Boolean(
                (result as PromiseFulfilledResult<ProjectFactsSummary>).value
                  ?.thisWeekZero,
              )
            );
          })
          .map((project) => project.name || `#${project.id}`),
      });
      setIntakeError(
        [
          hasFailure
            ? `部分项目（${failedCount} 个）的投递统计取不到，数字不完整`
            : '',
          truncated ? '统计已达到上限，数字为下限' : '',
          hasSkipped ? `还有 ${skippedCount} 个项目未纳入统计` : '',
        ]
          .filter(Boolean)
          .join('；'),
      );
    } catch {
      setIntake(emptyIntakeOverview());
      setIntakeError('未归类统计暂时取不到，其余内容不受影响。');
    } finally {
      setIntakeLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadIntakeOverview();
  }, [loadIntakeOverview]);

  const loadSuggestions = useCallback(async () => {
    try {
      const [list, stats] = await Promise.all([
        superworkApi.getAiProactiveSuggestions(),
        superworkApi.getAiProactiveStats().catch(() => undefined),
      ]);
      setSuggestions(Array.isArray(list) ? list : []);
      setSuggestionStats(stats);
    } catch {
      setSuggestions([]);
    }
  }, []);

  useEffect(() => {
    void loadSuggestions();
  }, [loadSuggestions]);

  /** 后台刷新不卸载已读条目，权限拒绝则清除已保存的内容。 */
  const loadBriefs = useCallback(async () => {
    briefRequest.current?.abort();
    const request = new AbortController();
    briefRequest.current = request;
    setBriefLoading(true);
    try {
      const result = await superworkApi.getMyBriefs(
        formatShanghaiDate(),
        request.signal,
      );
      if (request.signal.aborted) return;
      readingPosition.current = currentBriefPosition(briefList.current);
      setBriefs(Array.isArray(result) ? result : []);
      setBriefError('');
    } catch (err) {
      if (request.signal.aborted) return;
      if (
        err instanceof ApiRequestError &&
        [401, 403, 404].some((code) => code === err.status || code === err.code)
      ) {
        readingPosition.current = currentBriefPosition(briefList.current);
        setBriefs(null);
        setBriefError('晨报已不可查看。');
      } else {
        setBriefError('晨报暂时无法更新，请稍后重试。');
      }
    } finally {
      if (!request.signal.aborted) setBriefLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadBriefs();
    return () => briefRequest.current?.abort();
  }, [loadBriefs]);

  /** 今日交接：沿用授权运行读取，只收窄到今天的 SYNC_CHECK，不在前端做权限判断。 */
  const loadSyncChecks = useCallback(async () => {
    setSyncLoading(true);
    setSyncError('');
    try {
      const result = await superworkApi.listAiRuns({
        kind: 'SYNC_CHECK',
        bizDate: formatShanghaiDate(),
      });
      setSyncChecks(Array.isArray(result) ? result : []);
    } catch {
      setSyncChecks([]);
      setSyncError('今日交接结果暂时拉取不到，稍后重试即可，其它内容不受影响。');
    } finally {
      setSyncLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadSyncChecks();
  }, [loadSyncChecks]);

  /** 待你拍板独立拉取：同时取待审批闸门与制品评审，失败只在本卡内提示，不影响工作台其它内容。 */
  const loadReviews = useCallback(async () => {
    setReviewLoading(true);
    setReviewError('');
    setGateError('');
    try {
      const [reviewResult, confResult] = await Promise.allSettled([
        superworkApi.getMyReviews('IN_REVIEW'),
        superworkApi.getMyConfirmations
          ? superworkApi.getMyConfirmations()
          : Promise.resolve(undefined),
      ]);
      if (reviewResult.status === 'fulfilled') {
        setReviews(Array.isArray(reviewResult.value) ? reviewResult.value : []);
      } else {
        setReviews([]);
        setReviewError('评审队列暂时拉取不到，稍后点重试即可，其它内容不受影响。');
      }
      if (confResult.status === 'fulfilled') {
        setPendingGates(confResult.value?.queue?.gates ?? []);
      } else {
        setPendingGates([]);
        setGateError('待拍板闸门暂时拉取不到，稍后点重试即可。');
      }
    } finally {
      setReviewLoading(false);
    }
  }, []);

  const decideGate = useCallback(
    async (gate: ConfirmationItem, approve: boolean, reason?: string) => {
      if (!superworkApi.batchConfirmations) return false;
      setDecidingGateId(gate.id);
      try {
        const res = await superworkApi.batchConfirmations({
          gates: [
            {
              id: gate.id,
              expectedAttempt: gate.expectedAttempt ?? 0,
              expectedRework: gate.expectedRework ?? 0,
            },
          ],
          approve,
          reason,
        });
        if (res.failures?.length) {
          message.warning(res.failures[0]);
          void loadReviews();
          return false;
        }
        message.success(
          approve
            ? '方案已拍板通过，云端任务将自动推进'
            : '已打回该方案，本次编码运行已终止',
        );
        setPendingGates((prev) => prev.filter((item) => item.id !== gate.id));
        void loadReviews();
        return true;
      } catch (err) {
        message.error(err instanceof Error ? err.message : '审批操作失败，请稍后重试');
        return false;
      } finally {
        setDecidingGateId(null);
      }
    },
    [loadReviews],
  );

  const confirmRejectGate = useCallback(async () => {
    if (!rejectGateTarget) return;
    const reason = rejectGateReason.trim();
    if (!reason) {
      message.warning('驳回必须写明原因');
      return;
    }
    const done = await decideGate(rejectGateTarget, false, reason);
    if (done) {
      setRejectGateTarget(null);
      setRejectGateReason('');
    }
  }, [decideGate, rejectGateReason, rejectGateTarget]);

  useEffect(() => {
    void loadReviews();
  }, [loadReviews]);

  /** 已通过待采纳：通过后条目停在 APPROVED，没这一组就永远没地方点采纳。 */
  const loadApproved = useCallback(async () => {
    try {
      const result = await superworkApi.getMyReviews('APPROVED');
      setApproved(Array.isArray(result) ? result : []);
    } catch {
      setApproved([]);
    }
  }, []);

  useEffect(() => {
    void loadApproved();
  }, [loadApproved]);

  /**
   * 详情抽屉的证据：按 project_fact.id 回查同项目事实，失败只影响证据区。
   * 故意不传 types：证据引用的多是 KEY_MATTER / WORKITEM / MEETING / EMAIL，
   * 一旦传了投递箱那套 types 就会把证据全滤成「不可见或已删除」。
   */
  const loadDetailFacts = useCallback(async (artifact: AiArtifact) => {
    const projectId = artifact.projectId;
    if (!projectId) {
      setDetailFacts([]);
      setDetailFactError('这条制品没关联项目，取不到证据事实。');
      return;
    }
    setDetailFactLoading(true);
    setDetailFactError('');
    try {
      const list = await superworkApi.listProjectFacts(projectId, {
        limit: 200,
      });
      setDetailFacts(Array.isArray(list) ? list : []);
    } catch {
      setDetailFacts([]);
      setDetailFactError('证据事实暂时拉取不到，正文不受影响，可点重试。');
    } finally {
      setDetailFactLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!detail) {
      setDetailFacts([]);
      setDetailFactError('');
      return;
    }
    void loadDetailFacts(detail);
  }, [detail, loadDetailFacts]);

  /** evidence 里的 id 映射到已拉回的事实，取不到的留空，由 UI 标「不可见」。 */
  const detailEvidence = useMemo(() => {
    if (!detail) return [] as Array<{ id: number; fact?: ProjectFact }>;
    const byId = new Map(
      detailFacts.map((fact) => [Number(fact.id), fact] as const),
    );
    return evidenceFactIds(detail.evidence).map((id) => ({
      id,
      fact: byId.get(id),
    }));
  }, [detail, detailFacts]);

  /** 采纳：APPROVED → APPLIED 并回写项目事实，成功后从本组移除。 */
  const applyArtifact = useCallback(async (artifact: AiArtifact) => {
    setApplyingId(artifact.id);
    try {
      await superworkApi.applyArtifact(artifact.id);
      setApproved((current) =>
        current.filter((item) => item.id !== artifact.id),
      );
      message.success('已采纳，回写为项目事实');
      return true;
    } catch (e) {
      message.error(e instanceof Error ? e.message : '采纳失败，请稍后重试');
      return false;
    } finally {
      setApplyingId(null);
    }
  }, []);

  /** 裁决：成功后本地移除该条，失败只弹提示，不动其它数据。 */
  const decideArtifact = useCallback(
    async (artifact: AiArtifact, approve: boolean, reason?: string) => {
      setDecidingId(artifact.id);
      try {
        await superworkApi.decideArtifact(artifact.id, approve, reason);
        setReviews((current) =>
          current.filter((item) => item.id !== artifact.id),
        );
        message.success(approve ? '已通过' : '已驳回');
        if (approve) void loadApproved();
        return true;
      } catch (e) {
        message.error(
          e instanceof Error ? e.message : '评审操作失败，请稍后重试',
        );
        return false;
      } finally {
        setDecidingId(null);
      }
    },
    [loadApproved],
  );

  const submitReject = useCallback(async () => {
    if (!rejectTarget) return;
    const reason = rejectReason.trim();
    if (!reason) {
      message.error('驳回原因必填，写清原因产出人才能返工');
      return;
    }
    const done = await decideArtifact(rejectTarget, false, reason);
    if (done) {
      setRejectTarget(null);
      setRejectReason('');
      setDetail(null);
    }
  }, [decideArtifact, rejectReason, rejectTarget]);

  const approveFromDetail = useCallback(async () => {
    if (!detail) return;
    const done = await decideArtifact(detail, true);
    if (done) {
      setDetail(null);
      void loadReviews();
      void loadApproved();
    }
  }, [decideArtifact, detail, loadApproved, loadReviews]);

  const applyFromDetail = useCallback(async () => {
    if (!detail) return;
    const done = await applyArtifact(detail);
    if (done) {
      setDetail(null);
      void loadReviews();
      void loadApproved();
    }
  }, [applyArtifact, detail, loadApproved, loadReviews]);

  const briefItems = useMemo(() => {
    const occurrences = new Map<string, number>();
    return (briefs ?? [])
      .flatMap((brief) =>
        parseBriefItems(brief.content).map((item) => {
          const identity = briefItemKey(brief.id, item);
          const occurrence = (occurrences.get(identity) ?? 0) + 1;
          occurrences.set(identity, occurrence);
          return { item, key: `${identity}-${occurrence}` };
        }),
      )
      .slice(0, 3);
  }, [briefs]);

  useLayoutEffect(() => {
    const position = readingPosition.current;
    readingPosition.current = null;
    if (!position) return;
    const list = briefList.current;
    const entry = Array.from(
      list?.querySelectorAll<HTMLElement>('[data-brief-key]') ?? [],
    ).find((item) => item.dataset.briefKey === position.key);
    if (entry && position.top !== undefined) {
      const delta = entry.getBoundingClientRect().top - position.top;
      const area = list ? briefScrollArea(list) : null;
      if (delta && area) area.scrollTop += delta;
      else if (delta) window.scrollBy({ top: delta, behavior: 'instant' });
    }
    if (position.focused && document.activeElement === document.body) {
      const target = entry?.contains(position.focused)
        ? position.focused
        : briefRefresh.current;
      target?.focus({ preventScroll: true });
    }
  }, [briefItems]);

  const restoredBrief = useRef<string | null>(null);
  useLayoutEffect(() => {
    const position =
      briefReturnFromState(route.state) ?? storedBriefReturn(route.key);
    if (!position || restoredBrief.current === route.key) return;
    if (briefs === null && briefError !== '晨报已不可查看。') return;
    restoredBrief.current = route.key;
    if (briefs === null || document.activeElement !== document.body) return;
    const list = briefList.current;
    const entry = Array.from(
      list?.querySelectorAll<HTMLElement>('[data-brief-key]') ?? [],
    ).find((row) => row.dataset.briefKey === position.itemKey);
    if (!entry) return;

    const area = list ? briefScrollArea(list) : null;
    const delta = entry.getBoundingClientRect().top - position.top;
    if (delta && area) area.scrollTop += delta;
    else if (delta) window.scrollBy({ top: delta, behavior: 'instant' });
    const action = Array.from(
      entry.querySelectorAll<HTMLElement>('[data-brief-action]'),
    ).find((link) => link.dataset.briefAction === position.actionKey);
    (action ?? entry).focus({ preventScroll: true });
  }, [briefs, briefError, route.key, route.state]);

  const openBriefAction = (
    event: MouseEvent<HTMLAnchorElement>,
    itemKey: string,
    href: string,
  ) => {
    if (
      event.defaultPrevented ||
      event.button !== 0 ||
      event.metaKey ||
      event.ctrlKey ||
      event.shiftKey ||
      event.altKey
    ) {
      return;
    }
    const entry = event.currentTarget.closest<HTMLElement>('[data-brief-key]');
    if (!entry) return;
    event.preventDefault();
    const state = rememberBriefReturn({
      sourceKey: route.key,
      itemKey,
      actionKey: briefFingerprint(href),
      top: entry.getBoundingClientRect().top,
    });
    navigate(href, { state });
  };

  /** 去做：标记已处理并带着提示词进助手页（输入框已填好，回车即成任务）。 */
  const applySuggestion = (suggestion: AiProactiveSuggestion) => {
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    void superworkApi.acceptAiProactive(suggestion.id).catch(() => undefined);
    navigate(
      `/ai-assistant?prefill=${encodeURIComponent(suggestion.draft || suggestion.prompt)}`,
    );
  };

  /** 去处理：深链到具体周报/事项（抽屉已就位）。 */
  const openSuggestionTarget = (suggestion: AiProactiveSuggestion) => {
    if (!suggestion.targetPath) return;
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    void superworkApi.acceptAiProactive(suggestion.id).catch(() => undefined);
    navigate(suggestion.targetPath);
  };

  const dismissSuggestion = (suggestion: AiProactiveSuggestion) => {
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    void superworkApi.dismissAiProactive(suggestion.id).catch(() => undefined);
  };

  const currentMonth = dayjs().format('YYYY-MM');
  const metrics = useMemo(() => {
    const monthStart = dayjs(`${currentMonth}-01`).startOf('month');
    const overdueTasks = data.tasks.filter((item) => item.overdueIncomplete);
    const riskMatters = data.matters.filter((item) =>
      riskMatter.includes(String(item.status || '')),
    );
    const progressingOpps = data.opportunities.filter((item) =>
      progressingOpp.includes(item.status),
    );
    const inProgressReqs = data.requirements.filter((item) =>
      inProgressReq.includes(item.status || ''),
    );
    const pendingReleaseReqs = data.requirements.filter(
      (item) => item.status === '待上线',
    );
    const deliveredThisMonth = data.requirements.filter(
      (item) =>
        deliveredReq.includes(item.status || '') &&
        item.updatedAt &&
        dayjs(item.updatedAt).isAfter(monthStart.subtract(1, 'millisecond')),
    ).length;
    const draftQuotations = data.quotations.filter(
      (item) => item.status === 'DRAFT',
    ).length;
    return {
      overdueTasks: overdueTasks.length,
      inProgressTasks: count(data.taskSummary.inProgressCount),
      pendingTasks: count(data.taskSummary.pendingCount),
      riskMatters: riskMatters.length,
      progressingOpps: progressingOpps.length,
      draftQuotations,
      inProgressReqs: inProgressReqs.length,
      pendingReleaseReqs: pendingReleaseReqs.length,
      deliveredThisMonth,
    };
  }, [data, currentMonth]);

  const widgets = useMemo(
    () => [
      {
        label: '逾期任务',
        value: metrics.overdueTasks,
        note: loading
          ? '进行中 — · 待开始 —'
          : `进行中 ${metrics.inProgressTasks} · 待开始 ${metrics.pendingTasks}`,
        tone: 'danger' as DotTone,
        to: '/tasks',
      },
      {
        label: '风险大事儿',
        value: metrics.riskMatters,
        note: '有风险 / 已阻塞',
        tone: 'warning' as DotTone,
        to: '/key-matters',
      },
      {
        label: '跟进中商机',
        value: metrics.progressingOpps,
        note: loading ? '报价草稿 —' : `报价草稿 ${metrics.draftQuotations}`,
        tone: 'success' as DotTone,
        to: '/opportunities',
      },
      {
        label: '进行中需求',
        value: metrics.inProgressReqs,
        note: loading
          ? '待上线 — · 本月交付 —'
          : `待上线 ${metrics.pendingReleaseReqs} · 本月交付 ${metrics.deliveredThisMonth}`,
        tone: 'primary' as DotTone,
        to: '/requirements',
      },
    ],
    [loading, metrics],
  );

  const sortedMatters = useMemo(
    () =>
      data.matters
        .filter((item) => riskMatter.includes(String(item.status || '')))
        .concat(
          data.matters.filter(
            (item) => !riskMatter.includes(String(item.status || '')),
          ),
        )
        .slice(0, 5),
    [data.matters],
  );

  /** 同一项目当天只展示最新一条，避免多个成员的同步结果把卡片刷满。 */
  const syncRows = useMemo(() => {
    const seen = new Set<number>();
    return syncChecks
      .filter((run) => {
        if (!run.projectId || seen.has(run.projectId)) return false;
        seen.add(run.projectId);
        return true;
      })
      .slice(0, 5);
  }, [syncChecks]);

  const now = dayjs();
  const dateLabel = `${now.month() + 1} 月 ${now.date()} 日 · ${WEEKDAYS_ZH[now.day()]}`;
  const headerTitle = timeGreeting(initialState?.currentUser?.realName);
  const headerSummary = useMemo(() => {
    if (loading || reviewLoading) return '正在同步今日工作台概览…';
    const parts: string[] = [];
    const pendingDecisionCount = pendingGates.length + reviews.length;
    if (pendingDecisionCount > 0)
      parts.push(`有 ${pendingDecisionCount} 项待拍板`);
    if (metrics.riskMatters > 0)
      parts.push(`${metrics.riskMatters} 项大事儿需要关注`);
    if (metrics.overdueTasks > 0)
      parts.push(`${metrics.overdueTasks} 项任务已逾期`);
    if (parts.length) return `${parts.join('，')}。`;
    return '当前节奏平稳，可直接进入各模块推进。';
  }, [
    loading,
    metrics.overdueTasks,
    metrics.riskMatters,
    pendingGates.length,
    reviewLoading,
    reviews.length,
  ]);

  const hasBriefContent = briefItems.length > 0 || Boolean(briefError);
  const hasSyncContent = syncRows.length > 0 || Boolean(syncError);
  const isBriefSyncCollapsed = !hasBriefContent && !hasSyncContent;
  const briefInitialLoading = briefLoading && briefs === null && !briefError;
  const anyBriefSyncLoading = briefInitialLoading || syncLoading;

  const focusFooterLink =
    focusTab === 'matters'
      ? { to: '/key-matters', label: '查看全部大事儿' }
      : focusTab === 'opportunities'
        ? { to: '/opportunities', label: '查看全部商机' }
        : { to: '/requirements', label: '查看全部需求' };

  const renderIntakeMeta = () => (
    <div className="sw-wb-intake-meta">
      {intakeLoading ? (
        <span className="sw-wb-muted">正在统计未归类…</span>
      ) : (
        <Tooltip title={INTAKE_SCOPE_HINT}>
          <span className="sw-wb-intake-line">
            未归类：
            <Link to="/emails?ungrouped=1">
              {intakeNumber(intake.emails)} 封邮件
            </Link>
            <span className="sw-wb-sep">/</span>
            <Link to="/projects">
              {intakeNumber(intake.files)} 个待补文件
            </Link>
            <span className="sw-wb-sep">·</span>
            {intake.isolated === null
              ? '本机隔离（仅本机可见）'
              : `本机隔离 ${intake.isolated} 个`}
          </span>
        </Tooltip>
      )}
      {!intakeLoading && intakeError ? (
        <span className="sw-wb-intake-warn">{intakeError}</span>
      ) : null}
      {intake.weekZero.length > 0 ? (
        <span className="sw-wb-intake-zero">
          本周 0 新事实：{intake.weekZero.slice(0, 3).join('、')}
          {intake.weekZero.length > 3
            ? ` 等 ${intake.weekZero.length} 个项目`
            : ''}
          。按 SOP 周五清一遍未归类，缺料就转发到项目邮箱
          inbox+&lt;编码&gt;@，别让夜里空转。
        </span>
      ) : null}
    </div>
  );

  return (
    <div className="sw-page sw-workbench">
      <div className="sw-wb-shell">
        {error ? (
          <Alert
            className="sw-wb-alert"
            type={
              data.requirements.length || data.tasks.length
                ? 'warning'
                : 'error'
            }
            showIcon
            message="工作台数据不完整"
            description={error}
            action={
              <Button size="small" onClick={() => void load()}>
                重试
              </Button>
            }
          />
        ) : null}

        <header className="sw-wb-header">
          <div className="sw-wb-header-copy">
            <span className="sw-wb-date">{dateLabel}</span>
            <h1 className="sw-wb-title">{headerTitle}</h1>
            <p className="sw-wb-summary">{headerSummary}</p>
          </div>
          <div className="sw-wb-header-actions">
            <Button
              className="sw-wb-pill-btn"
              icon={<InboxOutlined />}
              onClick={() => navigate('/projects')}
            >
              投递素材
            </Button>
            <Button
              className="sw-wb-pill-btn sw-wb-icon-pill"
              aria-label="刷新工作台"
              icon={<ReloadOutlined />}
              loading={loading}
              onClick={() => {
                void load();
                void loadIntakeOverview();
                void loadSyncChecks();
                void loadBriefs();
                void loadReviews();
                void loadApproved();
                void loadSuggestions();
              }}
            >
              刷新
            </Button>
            <Link className="sw-wb-pill-primary" to="/statistics">
              BU 驾驶舱
              <ArrowRightOutlined />
            </Link>
          </div>
        </header>

        <section className="sw-wb-bento-top" aria-label="核心待办与指标">
          <div className="sw-wb-card sw-wb-card-decisions">
            <div className="sw-wb-card-head">
              <div className="sw-wb-card-head-main">
                <h2 className="sw-wb-card-title">待你拍板</h2>
                <span className="sw-wb-card-sub">
                  夜间自动产出，确认后回写项目事实
                </span>
              </div>
              {pendingGates.length + reviews.length > 0 ? (
                <span className="sw-wb-count-pill">
                  {pendingGates.length + reviews.length} 项待审
                </span>
              ) : (
                <Link className="sw-wb-text-link" to="/projects">
                  项目中心
                  <ArrowRightOutlined />
                </Link>
              )}
            </div>

            <div className="sw-wb-card-body">
              {reviewLoading ? (
                <Skeleton active paragraph={{ rows: 3 }} />
              ) : (reviewError || gateError) &&
                pendingGates.length === 0 &&
                reviews.length === 0 ? (
                <Alert
                  type="warning"
                  showIcon
                  message="评审队列没加载出来"
                  description={reviewError || gateError}
                  action={
                    <Button size="small" onClick={() => void loadReviews()}>
                      重试
                    </Button>
                  }
                />
              ) : pendingGates.length || reviews.length ? (
                <>
                  {gateError || reviewError ? (
                    <Alert
                      type="warning"
                      showIcon
                      style={{ marginBottom: 10 }}
                      message={[gateError, reviewError].filter(Boolean).join('；')}
                      action={
                        <Button size="small" onClick={() => void loadReviews()}>
                          重试
                        </Button>
                      }
                    />
                  ) : null}
                  <ul className="sw-wb-list">
                  {pendingGates.slice(0, 5).map((gate) => (
                    <li className="sw-wb-row" key={`gate-${gate.id}`}>
                      <div className="sw-wb-row-main">
                        <span className="sw-wb-dot is-warning" aria-hidden />
                        <div className="sw-wb-row-copy">
                          <Typography.Link
                            className="sw-wb-row-title"
                            onClick={() =>
                              navigate(
                                gate.runId
                                  ? `/ai-runs?focus=${gate.runId}`
                                  : '/ai-runs',
                              )
                            }
                          >
                            {gate.detail || gate.title}
                          </Typography.Link>
                          <span className="sw-wb-row-meta">方案闸门</span>
                        </div>
                      </div>
                      <div className="sw-wb-row-actions">
                        <Button
                          size="small"
                          type="text"
                          className="sw-wb-ghost-danger"
                          disabled={decidingGateId === gate.id}
                          onClick={() => {
                            setRejectGateTarget(gate);
                            setRejectGateReason('');
                          }}
                        >
                          驳回
                        </Button>
                        <Button
                          size="small"
                          type="primary"
                          className="sw-wb-pill-sm"
                          loading={decidingGateId === gate.id}
                          onClick={() => void decideGate(gate, true)}
                        >
                          通过
                        </Button>
                      </div>
                    </li>
                  ))}
                  {reviews.slice(0, 5).map((artifact) => (
                    <li className="sw-wb-row" key={artifact.id}>
                      <div className="sw-wb-row-main">
                        <span className="sw-wb-dot is-primary" aria-hidden />
                        <div className="sw-wb-row-copy">
                          <Typography.Link
                            className="sw-wb-row-title sw-artifact-title"
                            onClick={() => setDetail(artifact)}
                          >
                            {artifact.title}
                          </Typography.Link>
                          <span className="sw-wb-row-meta">
                            {artifactKindLabel[artifact.kind || ''] ||
                              artifact.kind ||
                              '制品'}
                          </span>
                        </div>
                      </div>
                      <div className="sw-wb-row-actions">
                        <Button
                          size="small"
                          type="text"
                          className="sw-wb-ghost-danger"
                          disabled={decidingId === artifact.id}
                          onClick={() => {
                            setRejectTarget(artifact);
                            setRejectReason('');
                          }}
                        >
                          驳回
                        </Button>
                        <Button
                          size="small"
                          type="primary"
                          className="sw-wb-pill-sm"
                          loading={decidingId === artifact.id}
                          onClick={() => void decideArtifact(artifact, true)}
                        >
                          通过
                        </Button>
                      </div>
                    </li>
                  ))}
                </ul>
                </>
              ) : (
                <div className="sw-wb-inline-empty">
                  <span className="sw-wb-dot is-muted" aria-hidden />
                  <span className="sw-wb-inline-empty-text">
                    暂无待拍板方案，夜间草稿送审后会出现在这里
                  </span>
                  <Button
                    size="small"
                    type="link"
                    className="sw-wb-inline-link-btn"
                    onClick={() => navigate('/projects')}
                  >
                    去项目看看
                  </Button>
                </div>
              )}

              {approved.length > 0 ? (
                <div className="sw-wb-subsection">
                  <div className="sw-wb-subhead">
                    <span className="sw-wb-subhead-title">已通过待采纳</span>
                    <span className="sw-wb-subhead-note">
                      采纳后回写为项目事实
                    </span>
                  </div>
                  <ul className="sw-wb-list">
                    {approved.slice(0, 5).map((artifact) => (
                      <li
                        className="sw-wb-row"
                        key={`approved-${artifact.id}`}
                      >
                        <div className="sw-wb-row-main">
                          <span className="sw-wb-dot is-success" aria-hidden />
                          <div className="sw-wb-row-copy">
                            <Typography.Link
                              className="sw-wb-row-title sw-artifact-title"
                              onClick={() => setDetail(artifact)}
                            >
                              {artifact.title}
                            </Typography.Link>
                            <span className="sw-wb-row-meta">已通过</span>
                          </div>
                        </div>
                        <div className="sw-wb-row-actions">
                          <Button
                            size="small"
                            type="primary"
                            className="sw-wb-pill-sm"
                            loading={applyingId === artifact.id}
                            onClick={() => void applyArtifact(artifact)}
                          >
                            采纳落地
                          </Button>
                        </div>
                      </li>
                    ))}
                  </ul>
                </div>
              ) : null}

              <div
                className={`sw-wb-brief-zone ${
                  isBriefSyncCollapsed ? 'is-collapsed' : 'is-expanded'
                }`}
              >
                <div className="sw-wb-brief-bar">
                  <div className="sw-wb-brief-bar-left">
                    {hasBriefContent ? (
                      <span className="sw-wb-subhead-title">
                        今日安排（AI 晨报）
                      </span>
                    ) : (
                      <>
                        <span className="sw-wb-dot is-muted" aria-hidden />
                        <span className="sw-wb-silent-text">
                          {isBriefSyncCollapsed
                            ? anyBriefSyncLoading
                              ? '正在同步今日晨报与下班交接…'
                              : '今日暂无新晨报与下班交接'
                            : briefInitialLoading
                              ? '正在同步今日晨报…'
                              : '今日暂无新晨报'}
                        </span>
                      </>
                    )}
                  </div>
                  <div className="sw-wb-brief-bar-right">
                    {isBriefSyncCollapsed && !anyBriefSyncLoading ? (
                      <Link className="sw-wb-text-link" to="/projects">
                        去项目投递
                      </Link>
                    ) : null}
                    <Button
                      ref={briefRefresh}
                      type="text"
                      size="small"
                      className="sw-wb-refresh-mini"
                      icon={<ReloadOutlined />}
                      aria-label="刷新晨报"
                      loading={briefLoading}
                      onClick={() => void loadBriefs()}
                    />
                  </div>
                </div>

                {briefItems.length > 0 ? (
                  <ul className="sw-wb-list sw-wb-brief-list" ref={briefList}>
                    {briefItems.map(({ item, key }) => {
                      const actions = new Map(
                        (Array.isArray(item.links) ? item.links : [])
                          .map((value) =>
                            briefLink(value, window.location.origin),
                          )
                          .filter((link) => link !== undefined)
                          .map((link) => [link.href, link] as const),
                      );
                      return (
                        <li
                          className="sw-wb-row sw-wb-brief-row"
                          key={key}
                          data-brief-key={key}
                          tabIndex={-1}
                        >
                          <div className="sw-wb-row-main">
                            <span
                              className="sw-wb-dot is-primary"
                              aria-hidden
                            />
                            <div className="sw-wb-row-copy">
                              <span className="sw-wb-row-title">
                                {item.title}
                              </span>
                              {item.why ? (
                                <span className="sw-wb-row-meta">
                                  {item.why}
                                </span>
                              ) : null}
                              {actions.size > 0 ? (
                                <div className="sw-wb-brief-links">
                                  {Array.from(actions.values(), (link) =>
                                    link.internal ? (
                                      <Link
                                        className="sw-workbench-brief-link"
                                        key={link.href}
                                        to={link.href}
                                        data-brief-action={briefFingerprint(
                                          link.href,
                                        )}
                                        onClick={(event) =>
                                          openBriefAction(event, key, link.href)
                                        }
                                      >
                                        {link.label}
                                      </Link>
                                    ) : (
                                      <a
                                        className="sw-workbench-brief-link"
                                        key={link.href}
                                        href={link.href}
                                        target="_blank"
                                        rel="noopener noreferrer"
                                      >
                                        {link.label}
                                      </a>
                                    ),
                                  )}
                                </div>
                              ) : null}
                            </div>
                          </div>
                        </li>
                      );
                    })}
                  </ul>
                ) : null}

                {briefError ? (
                  <Alert
                    className="sw-workbench-brief-warning"
                    type="warning"
                    showIcon
                    title={briefError}
                    description={
                      briefItems.length ? '已保留上次加载的安排。' : undefined
                    }
                    action={
                      <Button
                        size="small"
                        aria-label="重试刷新晨报"
                        loading={briefLoading}
                        onClick={() => void loadBriefs()}
                      >
                        重试
                      </Button>
                    }
                  />
                ) : null}

                {hasSyncContent ? (
                  <div className="sw-wb-sync-block">
                    <div className="sw-wb-subhead">
                      <span className="sw-wb-subhead-title">今日交接</span>
                      <span className="sw-wb-subhead-note">
                        18:30 检查项目资料是否够晚上接着干
                      </span>
                    </div>
                    {syncError ? (
                      <Alert
                        type="warning"
                        showIcon
                        message="交接结果没加载出来"
                        description={syncError}
                        action={
                          <Button
                            size="small"
                            aria-label="重试交接检查"
                            onClick={() => void loadSyncChecks()}
                          >
                            重试
                          </Button>
                        }
                      />
                    ) : (
                      <ul className="sw-wb-list">
                        {syncRows.map((run) => {
                          const summary = parseSyncCheckSummary(run.summary);
                          const summaryState = summary.state;
                          const running = run.status === 'RUNNING';
                          const retryable =
                            run.status === 'PENDING' &&
                            summaryState === 'RETRYABLE';
                          const pending =
                            run.status === 'PENDING' && !retryable;
                          const ready =
                            run.status === 'SUCCEEDED' &&
                            summaryState === 'READY';
                          const needsInput =
                            run.status === 'SUCCEEDED' &&
                            summaryState === 'NEED_INPUT';
                          const inProgress = running || pending;
                          const tone: DotTone = inProgress
                            ? 'primary'
                            : ready
                              ? 'success'
                              : needsInput || retryable
                                ? 'warning'
                                : 'danger';
                          const text = running
                            ? '正在检查'
                            : retryable
                              ? '同步检查失败，可重试'
                              : pending
                                ? '待检查'
                                : ready
                                  ? summary.message || '资料可用'
                                  : needsInput
                                    ? summary.message || '待补资料'
                                    : run.status === 'SUCCEEDED'
                                      ? '检查完成，结果待确认'
                                      : '同步检查失败，请稍后重试';
                          const nextStep = running
                            ? '下一步：检查完成后刷新查看结果'
                            : retryable
                              ? '下一步：稍后重试'
                              : pending
                                ? '下一步：检查完成后刷新查看结果'
                                : needsInput
                                  ? '下一步：补充项目可共享的资料，夜间开始前会再次读取'
                                  : ready
                                    ? '下一步：夜间任务开始前会再核对最新资料'
                                    : run.status === 'SUCCEEDED'
                                      ? '下一步：刷新或查看运行记录确认结果'
                                      : '下一步：稍后重试或联系管理员';
                          return (
                            <li className="sw-wb-row" key={run.id}>
                              <div className="sw-wb-row-main">
                                <span
                                  className={`sw-wb-dot is-${tone}`}
                                  aria-hidden
                                />
                                <div className="sw-wb-row-copy">
                                  <span className="sw-wb-row-title">
                                    {run.projectId
                                      ? projectNames[run.projectId] ||
                                        `项目 #${run.projectId}`
                                      : '项目'}
                                  </span>
                                  <span className="sw-wb-row-meta">
                                    {nextStep}
                                  </span>
                                </div>
                              </div>
                              <div className="sw-wb-row-actions">
                                <span
                                  className={`sw-wb-status-text is-${tone}`}
                                >
                                  {text}
                                </span>
                                {needsInput ? (
                                  <Button
                                    size="small"
                                    className="sw-wb-pill-sm sw-wb-pill-subtle"
                                    onClick={() => navigate('/projects')}
                                  >
                                    去补资料
                                  </Button>
                                ) : null}
                              </div>
                            </li>
                          );
                        })}
                      </ul>
                    )}
                  </div>
                ) : null}

                {renderIntakeMeta()}
              </div>
            </div>
          </div>

          <div className="sw-wb-widgets" aria-label="核心指标">
            {widgets.map((widget) => (
              <Link
                className="sw-wb-widget"
                to={widget.to}
                key={widget.label}
              >
                <div className="sw-wb-widget-top">
                  <span className="sw-wb-widget-label">{widget.label}</span>
                  <span
                    className={`sw-wb-dot is-${widget.tone}`}
                    aria-hidden
                  />
                </div>
                <div className="sw-wb-widget-value">
                  {loading ? '—' : widget.value}
                </div>
                <div className="sw-wb-widget-note">{widget.note}</div>
              </Link>
            ))}
          </div>
        </section>

        <section className="sw-wb-bento-bottom" aria-label="建议与业务焦点">
          <div className="sw-wb-card sw-wb-card-ai">
            <div className="sw-wb-card-head">
              <div className="sw-wb-card-head-main">
                <h2 className="sw-wb-card-title">AI 建议</h2>
                {suggestionStats &&
                suggestionStats.done + suggestionStats.dismissed > 0 ? (
                  <span className="sw-wb-card-sub">
                    近 {suggestionStats.days} 天 · 采纳{' '}
                    {suggestionStats.adoptRate}% · 忽略{' '}
                    {suggestionStats.noiseRate}%
                  </span>
                ) : null}
              </div>
              <Link className="sw-wb-text-link" to="/ai-assistant">
                打开助手
                <ArrowRightOutlined />
              </Link>
            </div>
            <div className="sw-wb-card-body">
              {suggestions.length > 0 ? (
                <ul className="sw-wb-list">
                  {suggestions.slice(0, 3).map((suggestion) => (
                    <li className="sw-wb-row" key={suggestion.id}>
                      <div className="sw-wb-row-main">
                        <span className="sw-wb-dot is-primary" aria-hidden />
                        <div className="sw-wb-row-copy">
                          <span className="sw-wb-row-title">
                            {suggestion.title}
                          </span>
                          {suggestion.body ? (
                            <span className="sw-wb-row-meta">
                              {suggestion.body}
                            </span>
                          ) : null}
                        </div>
                      </div>
                      <div className="sw-wb-row-actions">
                        <Button
                          size="small"
                          type="text"
                          className="sw-wb-ghost-muted"
                          onClick={() => dismissSuggestion(suggestion)}
                        >
                          忽略
                        </Button>
                        {suggestion.targetPath ? (
                          <Button
                            size="small"
                            type="text"
                            className="sw-wb-ghost-muted"
                            onClick={() => openSuggestionTarget(suggestion)}
                          >
                            去处理
                          </Button>
                        ) : null}
                        <Button
                          size="small"
                          className="sw-wb-pill-sm sw-wb-pill-subtle"
                          onClick={() => applySuggestion(suggestion)}
                        >
                          去做
                        </Button>
                      </div>
                    </li>
                  ))}
                </ul>
              ) : (
                <div className="sw-wb-inline-empty">
                  <span className="sw-wb-dot is-muted" aria-hidden />
                  <span className="sw-wb-inline-empty-text">
                    当前没有新的 AI 建议，随时可打开助手发起任务
                  </span>
                </div>
              )}
            </div>
          </div>

          <div className="sw-wb-card sw-wb-card-focus">
            <div className="sw-wb-card-head">
              <h2 className="sw-wb-card-title">业务焦点</h2>
              <div
                className="sw-wb-segmented"
                role="tablist"
                aria-label="业务焦点分类"
              >
                {(
                  [
                    { key: 'matters', label: '大事儿' },
                    { key: 'opportunities', label: '商机' },
                    { key: 'requirements', label: '需求' },
                  ] as const
                ).map((tab) => (
                  <button
                    key={tab.key}
                    type="button"
                    role="tab"
                    aria-selected={focusTab === tab.key}
                    className={`sw-wb-seg-btn ${focusTab === tab.key ? 'is-active' : ''}`}
                    onClick={() => setFocusTab(tab.key)}
                  >
                    {tab.label}
                  </button>
                ))}
              </div>
            </div>
            <div className="sw-wb-card-body">
              {loading ? (
                <Skeleton active paragraph={{ rows: 4 }} />
              ) : focusTab === 'matters' ? (
                sortedMatters.length ? (
                  <ul className="sw-wb-list">
                    {sortedMatters.map((item) => {
                      const status = String(item.status || '未设置');
                      return (
                        <li className="sw-wb-row" key={String(item.id)}>
                          <div className="sw-wb-row-main">
                            <span
                              className={`sw-wb-dot is-${matterDotTone(status)}`}
                              aria-hidden
                            />
                            <div className="sw-wb-row-copy">
                              <Link
                                className="sw-wb-row-title"
                                to="/key-matters"
                              >
                                {String(item.title || '未命名事项')}
                              </Link>
                              <span className="sw-wb-row-meta">
                                {String(item.ownerName || '未指定负责人')} · 进度{' '}
                                {Number(item.progress || 0)}% · {status}
                              </span>
                            </div>
                          </div>
                          <Link className="sw-wb-row-link" to="/key-matters">
                            查看
                          </Link>
                        </li>
                      );
                    })}
                  </ul>
                ) : (
                  <div className="sw-wb-inline-empty">
                    <span className="sw-wb-dot is-muted" aria-hidden />
                    <span className="sw-wb-inline-empty-text">暂无大事儿</span>
                  </div>
                )
              ) : focusTab === 'opportunities' ? (
                data.opportunities.length ? (
                  <ul className="sw-wb-list">
                    {data.opportunities.slice(0, 5).map((item) => (
                      <li className="sw-wb-row" key={item.id}>
                        <div className="sw-wb-row-main">
                          <span
                            className={`sw-wb-dot is-${oppDotTone(item.status)}`}
                            aria-hidden
                          />
                          <div className="sw-wb-row-copy">
                            <Link
                              className="sw-wb-row-title"
                              to="/opportunities"
                            >
                              {item.name}
                            </Link>
                            <span className="sw-wb-row-meta">
                              {item.customer || '未填写客户'} ·{' '}
                              {item.nextFollowUp || '待安排跟进'} ·{' '}
                              {item.status}
                            </span>
                          </div>
                        </div>
                        <Link className="sw-wb-row-link" to="/opportunities">
                          跟进
                        </Link>
                      </li>
                    ))}
                  </ul>
                ) : (
                  <div className="sw-wb-inline-empty">
                    <span className="sw-wb-dot is-muted" aria-hidden />
                    <span className="sw-wb-inline-empty-text">暂无商机</span>
                  </div>
                )
              ) : data.requirements.length ? (
                <ul className="sw-wb-list">
                  {data.requirements.slice(0, 5).map((item) => (
                    <li className="sw-wb-row" key={String(item.id)}>
                      <div className="sw-wb-row-main">
                        <span
                          className={`sw-wb-dot is-${reqDotTone(item.status)}`}
                          aria-hidden
                        />
                        <div className="sw-wb-row-copy">
                          <Link
                            className="sw-wb-row-title"
                            to={`/requirements?id=${item.id}`}
                          >
                            {item.title}
                          </Link>
                          <span className="sw-wb-row-meta">
                            {item.reqNo || `REQ-${item.id}`} ·{' '}
                            {item.projectName || item.project || '未关联项目'} ·{' '}
                            {item.owner || '未分配'} ·{' '}
                            {item.status || '未设置'}
                          </span>
                        </div>
                      </div>
                      <Link
                        className="sw-wb-row-link"
                        to={`/requirements?id=${item.id}`}
                      >
                        详情
                      </Link>
                    </li>
                  ))}
                </ul>
              ) : (
                <div className="sw-wb-inline-empty">
                  <span className="sw-wb-dot is-muted" aria-hidden />
                  <span className="sw-wb-inline-empty-text">暂无需求数据</span>
                </div>
              )}
              <div className="sw-wb-card-foot">
                <Link className="sw-wb-text-link" to={focusFooterLink.to}>
                  {focusFooterLink.label}
                  <ArrowRightOutlined />
                </Link>
              </div>
            </div>
          </div>
        </section>
      </div>

      <Drawer
        open={Boolean(detail)}
        size="min(760px, 100vw)"
        destroyOnHidden
        rootClassName="sw-wb-drawer"
        title={detail?.title || '方案详情'}
        onClose={() => setDetail(null)}
        footer={
          detail ? (
            <div className="sw-artifact-actions">
              {detail.status === 'IN_REVIEW' ? (
                <>
                  <Button
                    type="text"
                    danger
                    className="sw-wb-pill-sm"
                    loading={decidingId === detail.id}
                    onClick={() => {
                      setRejectTarget(detail);
                      setRejectReason('');
                    }}
                  >
                    驳回
                  </Button>
                  <Button
                    type="primary"
                    className="sw-wb-pill-sm"
                    loading={decidingId === detail.id}
                    onClick={() => void approveFromDetail()}
                  >
                    通过
                  </Button>
                </>
              ) : null}
              {detail.status === 'APPROVED' ? (
                <Button
                  type="primary"
                  className="sw-wb-pill-sm"
                  loading={applyingId === detail.id}
                  onClick={() => void applyFromDetail()}
                >
                  采纳落地
                </Button>
              ) : null}
              <Button className="sw-wb-pill-sm" onClick={() => setDetail(null)}>
                关闭
              </Button>
            </div>
          ) : null
        }
      >
        {detail ? (
          <div className="sw-artifact-detail">
            <Space size={10} wrap className="sw-artifact-meta-bar">
              <span className="sw-wb-meta-chip">
                {artifactKindLabel[detail.kind || ''] || detail.kind || '制品'}
              </span>
              <span className="sw-wb-meta-chip">
                <span
                  className={`sw-wb-dot is-${artifactStatusDot[detail.status || ''] || 'muted'}`}
                  aria-hidden
                />
                {artifactStatusLabel[detail.status || ''] ||
                  detail.status ||
                  '未知状态'}
              </span>
              <Typography.Text type="secondary">
                产出人 #{detail.ownerUserId ?? '—'}
              </Typography.Text>
              <Typography.Text type="secondary">
                产出时间{' '}
                {detail.createdAt
                  ? dayjs(detail.createdAt).format('YYYY-MM-DD HH:mm')
                  : '—'}
              </Typography.Text>
            </Space>
            {detail.rejectReason ? (
              <Alert
                className="sw-artifact-reject"
                type="error"
                showIcon
                message="驳回原因"
                description={detail.rejectReason}
              />
            ) : null}
            <Typography.Title level={5} className="sw-artifact-heading">
              正文
            </Typography.Title>
            {detail.content?.trim() ? (
              <div className="sw-artifact-content">{detail.content}</div>
            ) : (
              <p className="sw-wb-muted">（没有正文）</p>
            )}
            <Typography.Title level={5} className="sw-artifact-heading">
              {detailEvidence.length
                ? `证据（${detailEvidence.length}）`
                : '证据'}
            </Typography.Title>
            {detailFactLoading ? (
              <Skeleton active title={false} paragraph={{ rows: 2 }} />
            ) : detailFactError ? (
              <Alert
                type="warning"
                showIcon
                message="证据没加载出来"
                description={detailFactError}
                action={
                  <Button
                    size="small"
                    onClick={() => void loadDetailFacts(detail)}
                  >
                    重试
                  </Button>
                }
              />
            ) : detailEvidence.length ? (
              <ul className="sw-artifact-evidence">
                {detailEvidence.map(({ id, fact }) => (
                  <li className="sw-artifact-evidence-item" key={`fact-${id}`}>
                    {fact ? (
                      <>
                        <Typography.Text strong>
                          {fact.title ||
                            (fact.digest || `fact#${id}`).slice(0, 80)}
                        </Typography.Text>
                        <div className="sw-artifact-evidence-meta">
                          <span>
                            {factSourceLabel[fact.sourceType || ''] ||
                              fact.sourceType ||
                              '未知来源'}
                          </span>
                          <span>
                            {fact.happenedAt
                              ? dayjs(fact.happenedAt).format(
                                  'YYYY-MM-DD HH:mm',
                                )
                              : '时间未知'}
                          </span>
                          {fact.sourceRef && isHttpUrl(fact.sourceRef) ? (
                            <a
                              href={fact.sourceRef}
                              target="_blank"
                              rel="noreferrer"
                            >
                              查看原文
                            </a>
                          ) : null}
                        </div>
                      </>
                    ) : (
                      <Typography.Text type="secondary">
                        {`fact#${id}（不可见或已删除）`}
                      </Typography.Text>
                    )}
                  </li>
                ))}
              </ul>
            ) : (
              <p className="sw-wb-muted">（没有证据）</p>
            )}
          </div>
        ) : null}
      </Drawer>

      <Modal
        open={Boolean(rejectTarget)}
        rootClassName="sw-wb-modal"
        title={`驳回：${rejectTarget?.title || ''}`}
        okText="确认驳回"
        okButtonProps={{ danger: true, className: 'sw-wb-pill-sm' }}
        cancelText="取消"
        cancelButtonProps={{ className: 'sw-wb-pill-sm' }}
        confirmLoading={decidingId !== null}
        onCancel={() => setRejectTarget(null)}
        onOk={() => void submitReject()}
      >
        <Input.TextArea
          rows={3}
          maxLength={500}
          value={rejectReason}
          placeholder="写清驳回原因，产出人据此返工（必填）"
          onChange={(e) => setRejectReason(e.target.value)}
        />
      </Modal>

      <Modal
        open={Boolean(rejectGateTarget)}
        rootClassName="sw-wb-modal"
        title="驳回方案闸门"
        okText="确认驳回"
        okButtonProps={{ danger: true, className: 'sw-wb-pill-sm' }}
        cancelText="取消"
        cancelButtonProps={{ className: 'sw-wb-pill-sm' }}
        confirmLoading={decidingGateId !== null}
        onCancel={() => setRejectGateTarget(null)}
        onOk={() => void confirmRejectGate()}
      >
        <Input.TextArea
          rows={3}
          maxLength={500}
          value={rejectGateReason}
          placeholder="写清打回原因，便于重新修订方案（必填）"
          onChange={(e) => setRejectGateReason(e.target.value)}
        />
      </Modal>
    </div>
  );
}
