import {
  ArrowRightOutlined,
  CheckSquareOutlined,
  CloseCircleOutlined,
  DashboardOutlined,
  FileTextOutlined,
  FlagOutlined,
  InboxOutlined,
  ReloadOutlined,
  RiseOutlined,
  WarningOutlined, BulbOutlined } from '@ant-design/icons';
import { Link, useLocation, useModel, useNavigate } from '@umijs/max';
import {
  Alert,
  Button,
  Card,
  Drawer,
  Empty,
  Input,
  message,
  Modal,
  Skeleton,
  Space,
  Statistic,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import dayjs from 'dayjs';
import { type MouseEvent, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  type AiArtifact,
  type AiBrief,
  type AiBriefItem,
  ApiRequestError,
  type ProjectFact,
  type QuotationListVO,
  type Requirement,
  type SalesOpportunity,
  superworkApi,
  type WorkItemRecord, type AiProactiveSuggestion, type AiProactiveStats, type ProjectFactsSummary,
  type ProjectRecord, type AiRunRow } from '@/services/superwork/api';
import {
  briefFingerprint, briefReturnFromState, forgetBriefReturn, rememberBriefReturn, storedBriefReturn,
} from '@/utils/briefReturn';
import { formatShanghaiDate } from '@/utils/format';
import { briefLink } from './briefLinks';
import './style.less';

type Matter = Record<string, unknown>;
type Snapshot = {
  requirements: Requirement[];
  tasks: WorkItemRecord[];
  taskSummary: Record<string, unknown>;
  defectSummary: Record<string, unknown>;
  matters: Matter[];
  opportunities: SalesOpportunity[];
  quotations: QuotationListVO[];
};
const emptySnapshot = (): Snapshot => ({
  requirements: [],
  tasks: [],
  taskSummary: {},
  defectSummary: {},
  matters: [],
  opportunities: [],
  quotations: [],
});
const inProgressReq = ['评估中', '设计中', '开发中', '测试中'];
const deliveredReq = ['已上线', '已交付', '已验收'];
const riskMatter = ['有风险', '已阻塞'];
const progressingOpp = ['初步接触', '需求确认', '方案报价', '商务谈判'];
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
  const links = Array.isArray(item.links) ? [...new Set(item.links.filter(
    (link): link is string => typeof link === 'string',
  ))].sort() : [];
  return `${briefId}-${briefFingerprint(JSON.stringify([item.title, item.why ?? '', links]))}`;
}

type BriefReadingPosition = { key?: string; top?: number; focused?: HTMLElement };

function briefScrollArea(list: HTMLElement): HTMLElement | null {
  return list.closest<HTMLElement>('.ant-pro-layout-content');
}

function currentBriefPosition(list: HTMLElement | null): BriefReadingPosition | null {
  if (!list) return null;
  const focused = document.activeElement instanceof HTMLElement && list.contains(document.activeElement)
    ? document.activeElement : undefined;
  const area = briefScrollArea(list)?.getBoundingClientRect();
  const firstVisible = Array.from(list.querySelectorAll<HTMLElement>('[data-brief-key]')).find((entry) => {
    const bounds = entry.getBoundingClientRect();
    return bounds.bottom > (area?.top ?? 0) && bounds.top < (area?.bottom ?? window.innerHeight);
  });
  const entry = focused?.closest<HTMLElement>('[data-brief-key]') ?? firstVisible;
  return entry ? { key: entry.dataset.briefKey, top: entry.getBoundingClientRect().top, focused } : null;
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
    <div>邮件 = 我名下还没归属到项目的邮件（用户级口径，跨项目只算一次，不能相加）</div>
    <div>待补文件 = 投进来的文件但还没有正文（项目级口径，可以跨项目相加）</div>
    <div>隔离 = 文件名命中敏感规则、仅本机可见；服务端不知道条数，有值才显示数字</div>
  </div>
);
/** 未归类汇总是跨项目的：要按页拉全，不能只看第 1 页。 */
const INTAKE_PAGE_SIZE = 100;
/** 页数封顶，接口异常返回空页 / total 不对时不会死循环。 */
const INTAKE_MAX_PAGES = 20;
/** 项目数上限：再多就只统计前 500 个，避免一屏打上百次请求。 */
const INTAKE_MAX_PROJECTS = 500;
const reqTone = (status?: string) => {
  if (deliveredReq.includes(status || '')) return 'success';
  if (status === '待上线' || status === '测试中') return 'warning';
  if (status === '已拒绝') return 'error';
  return 'processing';
};
const matterTone = (status?: string) => {
  if (status === '已完成') return 'success';
  if (riskMatter.includes(status || '')) return 'error';
  if (status === '推进中') return 'processing';
  return 'default';
};
const oppTone = (status?: string) => {
  if (status === '已成交') return 'success';
  if (status === '已流失') return 'error';
  if (status === '暂停推进') return 'default';
  if (status === '方案报价' || status === '商务谈判') return 'warning';
  return 'processing';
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
const artifactStatusTone: Record<string, string> = {
  IN_REVIEW: 'processing',
  APPROVED: 'success',
  REJECTED: 'error',
  APPLIED: 'cyan',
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

export default function WorkbenchPage() {
  const { initialState } = useModel('@@initialState');
  const navigate = useNavigate();
  const route = useLocation();
  const [data, setData] = useState<Snapshot>(emptySnapshot);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  /** 未归类 / 已隔离：只在本卡尾部提示，拉了不到就显示占位，不影响别的内容。 */
  const [intake, setIntake] = useState<IntakeOverview>(emptyIntakeOverview);
  const [intakeLoading, setIntakeLoading] = useState(true);
  const [intakeError, setIntakeError] = useState('');
  const [suggestions, setSuggestions] = useState<AiProactiveSuggestion[]>([]);
  const [suggestionStats, setSuggestionStats] = useState<AiProactiveStats>();
  const [briefs, setBriefs] = useState<AiBrief[] | null>(null);
  const briefRequest = useRef<AbortController | null>(null);
  const briefList = useRef<HTMLUListElement | null>(null);
  const briefRefresh = useRef<HTMLButtonElement | HTMLAnchorElement | null>(null);
  const readingPosition = useRef<BriefReadingPosition | null>(null);
  const [briefLoading, setBriefLoading] = useState(true);
  const [briefError, setBriefError] = useState('');
  const [syncChecks, setSyncChecks] = useState<AiRunRow[]>([]);
  const [syncLoading, setSyncLoading] = useState(true);
  const [syncError, setSyncError] = useState('');
  /** 工作台已有按页拉取的项目列表，顺手给交接卡显示项目名，不额外发请求。 */
  const [projectNames, setProjectNames] = useState<Record<number, string>>({});
  const [reviews, setReviews] = useState<AiArtifact[]>([]);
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
        defectResult,
        matterResult,
        opportunityResult,
        quotationResult,
      ] = await Promise.allSettled([
        superworkApi.getRequirements({ size: 100 }),
        superworkApi.getTaskOverview(),
        superworkApi.getDefectOverview({ size: 20 }),
        superworkApi.getKeyMatters(),
        superworkApi.getSalesOpportunities(),
        superworkApi.getQuotations({ size: 20 }),
      ]);
      const failed = [
        requirementResult,
        taskResult,
        defectResult,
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
        defectSummary:
          defectResult.status === 'fulfilled'
            ? defectResult.value.summary || {}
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
      if (failed.length === 6) {
        const first = failed[0] as PromiseRejectedResult;
        throw first.reason instanceof Error
          ? first.reason
          : new Error('工作台数据加载失败');
      }
      if (failed.length)
        setError(`部分模块暂不可用（${failed.length}），已展示其余数据。`);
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
      // 按页拉全：只取第 1 页会把第 21 个项目之后的全漏掉，总数和本周零新增就残缺。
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
          // 末页（不满一页）或已够 total 就收工
        if (records.length < INTAKE_PAGE_SIZE) break;
        if (total > 0 && projects.length >= total) break;
        }
        /**
         * 被主动跳过、没纳入统计的项目数。
       * 接口给了 total 就算差额；没 total 时只能看「是不是跑满了页数上限」：
       * 停在上限页且那页还是满页 ⇔ 后面大概率还有没拉到的，最少按 1 个算。
       * 这个数必须往上报：被跳过的项目里可能还有待补文件 / 未归类邮件，不体现就是少计。
       */
      // 第 2 条（被下面 slice 丢掉的数量）不能省：没给 total 时循环可能因末页不满正常结束，
      // 但已收集的项目早超过 INTAKE_MAX_PROJECTS，slice 会静默丢弃，不取最大就又是一次静默少计。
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
        // 仅开发辅助：真正的提示必须出现在界面上（见下面 intakeError 的 skipped 分句）。
        console.warn(
          `[workbench] 未归类汇总只统计前 ${INTAKE_MAX_PROJECTS} 个项目（接口 total=${total || '未知'}），其余 ${skippedCount} 个已跳过`,
        );
      }
      if (!projects.length) {
        // 空列表分两种：真的一个项目都没有，还是「接口 total 说 >0、records 却是空」
        // （统计与列表之间被并发删除 / 后端过滤）。后者不是干净的空，
        // 跳过数必须按下面同一套口径往上报，否则界面会默默清空统计，又是一次静默少计。
        setIntake(emptyIntakeOverview());
        setIntakeError(
          skippedCount > 0 ? `还有 ${skippedCount} 个项目未纳入统计` : '',
        );
        // loading 由外层 finally 释放，这里提前 return 不会卡住。
        return;
      }
      const results = await Promise.allSettled(
        projects.map((project) =>
          superworkApi.getProjectFactsSummary(project.id),
        ),
      );
      // 失败的项目不能直接丢掉：丢掉后剩下的项目照样求和，会给出一个偏小的「确定数字」。
        const failedCount = results.filter(
          (item) => item.status === 'rejected',
        ).length;
        const summaries = results
        .filter(
            (item): item is PromiseFulfilledResult<ProjectFactsSummary> =>
              item.status === 'fulfilled',
        )
        .map((item) => item.value || {});
        // 后端只统计了前 N 条：数字是下限，界面要说清楚。
        const truncated = summaries.some((item) => item.truncated === true);
        // 用户级口径：同一个数在每个项目里都一样，取第一个非 null 即可，失败不影响它。
        const emailsKnown = summaries.reduce<number | null>(
          (found, item) =>
          found ??
            (typeof item.ungrouped === 'number' && Number.isFinite(item.ungrouped)
              ? item.ungrouped
              : null),
        null,
        );
        const hasFailure = failedCount > 0;
        /**
         * 有项目被主动跳过时，emails / files / isolated 全部置 null：
         * 跳掉的那部分项目里可能还有未归类邮件、待补文件，任何求和都会偏小。
         * 宁可显示占位，也不给一个看上去确定的少计数字。
         */
        const hasSkipped = skippedCount > 0;
        const emails = hasSkipped ? null : emailsKnown;
        setIntake({
          // ungrouped 是**用户级**口径（我名下没归属的邮件）：每个项目的汇总里都是同一个数，
          // 跨项目相加会重复计算，所以只取第一个非 null 的值，不求和。
        // 一个都没取到就是 null（有失败时更是如此），界面显示占位。
        emails,
        // ungroupedFiles 是**项目级**口径（投上来但没正文），本来可以放心求和；
        // 但只要有一个项目失败（或整批项目被跳过），总和就不完整——宁可显示占位，也不给错数。
        files: hasFailure || hasSkipped
          ? null
          : sumKnown(summaries.map((item) => item.ungroupedFiles)),
        // isolated 恒为 null（是否隔离只有本机客户端知道），不参与求和；
        // 全 null 时界面只说「本机隔离（仅本机可见）」，有值才显示数字。
        // 有失败 / 有跳过时同样置 null：缺了项目的「有值」也是残缺的。
        isolated: hasFailure || hasSkipped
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
              Boolean((result as PromiseFulfilledResult<ProjectFactsSummary>).value?.thisWeekZero)
            );
          })
          .map((project) => project.name || `#${project.id}`),
        });
        // 提示只挂在「未归类」这一行，不影响晨报、评审卡和今日安排。
        // 失败 / 截断 / 主动跳过合并成一句话，用分号分隔，不堆多条 alert。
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
      setSuggestions(list);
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
      const result = await superworkApi.getMyBriefs(formatShanghaiDate(), request.signal);
      if (request.signal.aborted) return;
      readingPosition.current = currentBriefPosition(briefList.current);
      setBriefs(Array.isArray(result) ? result : []);
      setBriefError('');
    } catch (error) {
      if (request.signal.aborted) return;
      if (error instanceof ApiRequestError && [401, 403, 404].some(
        (code) => code === error.status || code === error.code,
      )) {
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
  /** 待我评审独立拉取：失败只在本卡内提示，不影响工作台其它内容。 */
  const loadReviews = useCallback(async () => {
    setReviewLoading(true);
    setReviewError('');
    try {
      const result = await superworkApi.getMyReviews('IN_REVIEW');
      // 空队列时后端可能返回 data=null，兜底成数组，别让渲染崩掉整页。
      setReviews(Array.isArray(result) ? result : []);
    } catch {
      setReviews([]);
      setReviewError('评审队列暂时拉取不到，稍后点重试即可，其它内容不受影响。');
    } finally {
      setReviewLoading(false);
    }
  }, []);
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
        // 通过后条目进了「已通过待采纳」组，刷新一下才能立刻采纳。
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
      // 从抽屉入口驳回时一并收起详情。
      setDetail(null);
    }
  }, [decideArtifact, rejectReason, rejectTarget]);
  /** 抽屉内的通过 / 采纳：成功后关抽屉并刷新两个列表（行内按钮逻辑不变）。 */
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
    return (briefs ?? []).flatMap((brief) => parseBriefItems(brief.content).map((item) => {
      const identity = briefItemKey(brief.id, item);
      const occurrence = (occurrences.get(identity) ?? 0) + 1;
      occurrences.set(identity, occurrence);
      return { item, key: `${identity}-${occurrence}` };
    })).slice(0, 3);
  }, [briefs]);

  useLayoutEffect(() => {
    const position = readingPosition.current;
    readingPosition.current = null;
    if (!position) return;
    const list = briefList.current;
    const entry = Array.from(list?.querySelectorAll<HTMLElement>('[data-brief-key]') ?? [])
      .find((item) => item.dataset.briefKey === position.key);
    if (entry && position.top !== undefined) {
      const delta = entry.getBoundingClientRect().top - position.top;
      const area = list ? briefScrollArea(list) : null;
      if (delta && area) area.scrollTop += delta;
      else if (delta) window.scrollBy({ top: delta, behavior: 'instant' });
    }
    // 元素被移除或移动时焦点可能回到 body；用户已主动转去其他控件时不抢回来。
    if (position.focused && document.activeElement === document.body) {
      const target = entry?.contains(position.focused) ? position.focused : briefRefresh.current;
      target?.focus({ preventScroll: true });
    }
  }, [briefItems]);
  const restoredBrief = useRef<string | null>(null);
  useLayoutEffect(() => {
    const position = briefReturnFromState(route.state) ?? storedBriefReturn(route.key);
    if (!position || restoredBrief.current === route.key) return;
    if (briefs === null && briefError !== '晨报已不可查看。') return;
    restoredBrief.current = route.key;
    forgetBriefReturn(position.sourceKey);
    if (briefs === null || document.activeElement !== document.body) return;
    const list = briefList.current;
    const entry = Array.from(list?.querySelectorAll<HTMLElement>('[data-brief-key]') ?? [])
      .find((row) => row.dataset.briefKey === position.itemKey);
    if (!entry) return;

    const area = list ? briefScrollArea(list) : null;
    const delta = entry.getBoundingClientRect().top - position.top;
    if (delta && area) area.scrollTop += delta;
    else if (delta) window.scrollBy({ top: delta, behavior: 'instant' });
    const action = Array.from(entry.querySelectorAll<HTMLElement>('[data-brief-action]'))
      .find((link) => link.dataset.briefAction === position.actionKey);
    (action ?? entry).focus({ preventScroll: true });
  }, [briefs, briefError, route.key, route.state]);

  const openBriefAction = (event: MouseEvent<HTMLAnchorElement>, itemKey: string, href: string) => {
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey
      || event.shiftKey || event.altKey) return;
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

  const monthStart = dayjs().startOf('month');
  const kpis = useMemo(() => {
    const overdueTasks = data.tasks.filter((item) => item.overdueIncomplete);
    const riskMatters = data.matters.filter((item) =>
      riskMatter.includes(String(item.status || '')),
    );
    const progressingOpps = data.opportunities.filter((item) =>
      progressingOpp.includes(item.status),
    );
    return [
      {
        label: '进行中需求',
        value: data.requirements.filter((item) =>
          inProgressReq.includes(item.status || ''),
        ).length,
        note: '评估 / 设计 / 开发 / 测试',
        color: '#2563eb',
        to: '/requirements',
      },
      {
        label: '待上线',
        value: data.requirements.filter((item) => item.status === '待上线')
          .length,
        note: '需要排入上线窗口',
        color: '#d97706',
        to: '/requirements',
      },
      {
        label: '进行中任务',
        value: count(data.taskSummary.inProgressCount),
        note: `待开始 ${count(data.taskSummary.pendingCount)}`,
        color: '#2563eb',
        to: '/tasks',
      },
      {
        label: '逾期任务',
        value: overdueTasks.length,
        note: '未完成且已过期',
        color: '#dc2626',
        to: '/tasks',
      },
      {
        label: '风险大事儿',
        value: riskMatters.length,
        note: '有风险 / 已阻塞',
        color: '#d97706',
        to: '/key-matters',
      },
      {
        label: '跟进中商机',
        value: progressingOpps.length,
        note: `报价草稿 ${data.quotations.filter((item) => item.status === 'DRAFT').length}`,
        color: '#7c3aed',
        to: '/opportunities',
      },
    ];
  }, [data]);
  const deliveredThisMonth = data.requirements.filter(
    (item) =>
      deliveredReq.includes(item.status || '') &&
      item.updatedAt &&
      dayjs(item.updatedAt).isAfter(monthStart.subtract(1, 'millisecond')),
  ).length;
  const openDefects = count(data.defectSummary.inProgressCount);
  const todayOpps = data.opportunities.filter((item) =>
    String(item.nextFollowUp || '').includes('今天'),
  );
  const attention = [
    {
      title: '逾期任务',
      text: kpis[3].value
        ? `有 ${kpis[3].value} 项任务已过期未完成。`
        : '暂无逾期任务。',
      tone: kpis[3].value ? 'danger' : 'blue',
      to: '/tasks',
      action: '去处理',
    },
    {
      title: '风险大事儿',
      text: kpis[4].value
        ? `有 ${kpis[4].value} 项大事儿处于风险或阻塞。`
        : '大事儿推进正常。',
      tone: kpis[4].value ? 'danger' : 'blue',
      to: '/key-matters',
      action: '看周进展',
    },
    {
      title: '今日待跟进',
      text: todayOpps.length
        ? `有 ${todayOpps.length} 条商机需要今天跟进。`
        : '今天没有标记待跟进的商机。',
      tone: todayOpps.length ? 'danger' : 'blue',
      to: '/opportunities',
      action: '去跟进',
    },
  ] as const;
  const shortcuts = [
    { to: '/requirements', label: '需求管理', icon: <FileTextOutlined /> },
    { to: '/tasks', label: '任务管理', icon: <CheckSquareOutlined /> },
    { to: '/defects', label: '缺陷管理', icon: <CloseCircleOutlined /> },
    { to: '/key-matters', label: '大事儿', icon: <FlagOutlined /> },
    { to: '/opportunities', label: '线索商机', icon: <RiseOutlined /> },
    { to: '/quotations', label: '报价单', icon: <FileTextOutlined /> },
    { to: '/statistics', label: 'BU 驾驶舱', icon: <DashboardOutlined /> },
  ];
  const greeting = initialState?.currentUser?.realName
    ? `${initialState.currentUser.realName}，今天先看这些。`
    : '今天先看这些。';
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

  return (
    <div className="sw-page sw-workbench">
      {error && (
        <Alert
          type={
            data.requirements.length || data.tasks.length ? 'warning' : 'error'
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
      )}
      <div className="sw-page-header">
        <div>
          <Typography.Title level={2}>工作台</Typography.Title>
          <Typography.Paragraph type="secondary">
            {greeting} 覆盖需求、任务、大事儿和商机，直接跳到要处理的模块。
          </Typography.Paragraph>
        </div>
        <Space>
          <Button
            type="primary"
            ghost
            icon={<InboxOutlined />}
            onClick={() => navigate('/projects')}
          >
            投递素材
          </Button>
          <Button
            aria-label="刷新工作台"
            icon={<ReloadOutlined />}
            loading={loading}
            onClick={() => {
                void load();
                void loadIntakeOverview();
                void loadSyncChecks();
                void loadBriefs();
            }}
          >
            刷新
          </Button>
          <Link to="/statistics">
            BU 驾驶舱 <ArrowRightOutlined />
          </Link>
        </Space>
      </div>
      {suggestions.length > 0 && (
        <Card
          variant="borderless"
          className="sw-workbench-ai"
          title={
            <Space size={8}>
              <BulbOutlined /> AI 建议
            </Space>
          }
          extra={
            <Space size={12}>
              {suggestionStats && suggestionStats.done + suggestionStats.dismissed > 0 && (
                <Typography.Text type="secondary">
                  近 {suggestionStats.days} 天：采纳 {suggestionStats.adoptRate}% ·
                  忽略 {suggestionStats.noiseRate}%
                </Typography.Text>
              )}
              <Link to="/ai-assistant">
                打开助手 <ArrowRightOutlined />
              </Link>
            </Space>
          }
        >
          <div className="sw-workbench-ai-list">
            {suggestions.slice(0, 3).map((suggestion) => (
              <div className="sw-workbench-ai-item" key={suggestion.id}>
                <div className="sw-workbench-ai-text">
                  <Typography.Text strong>{suggestion.title}</Typography.Text>
                  {suggestion.body && (
                    <Typography.Text type="secondary" ellipsis>
                      {suggestion.body}
                    </Typography.Text>
                  )}
                </div>
                <Space size={4}>
                  <Button
                    size="small"
                    type="primary"
                    ghost
                    onClick={() => applySuggestion(suggestion)}
                  >
                    去做
                  </Button>
                  {suggestion.targetPath && (
                    <Button
                      size="small"
                      type="text"
                      onClick={() => openSuggestionTarget(suggestion)}
                    >
                      去处理
                    </Button>
                  )}
                  <Button
                    size="small"
                    type="text"
                    onClick={() => dismissSuggestion(suggestion)}
                  >
                    忽略
                  </Button>
                </Space>
              </div>
            ))}
          </div>
        </Card>
      )}
      <Card
        variant="borderless"
        className="sw-workbench-brief"
        title="今日安排（AI 晨报）"
        extra={<Button ref={briefRefresh} type="text" size="small" icon={<ReloadOutlined />}
          aria-label="刷新晨报" loading={briefLoading} onClick={() => void loadBriefs()} />}
      >
        {briefLoading && briefs === null && !briefError ? (
          <Skeleton active paragraph={{ rows: 3 }} />
        ) : briefItems.length ? (
          <ul className="sw-recent-list" ref={briefList}>
            {briefItems.map(({ item, key }) => {
              const actions = new Map(
                (Array.isArray(item.links) ? item.links : [])
                  .map((value) => briefLink(value, window.location.origin))
                  .filter((link) => link !== undefined)
                  .map((link) => [link.href, link] as const),
              );
              return (
                <li className="sw-recent-item" key={key} data-brief-key={key} tabIndex={-1}>
                  <div className="sw-recent-meta">
                    <Typography.Text strong>{item.title}</Typography.Text>
                    {item.why ? <Typography.Text type="secondary">{item.why}</Typography.Text> : null}
                    {Array.from(actions.values(), (link) => link.internal ? (
                      <Link className="sw-workbench-brief-link" key={link.href} to={link.href}
                        data-brief-action={briefFingerprint(link.href)}
                        onClick={(event) => openBriefAction(event, key, link.href)}>
                        {link.label}
                      </Link>
                    ) : (
                      <a className="sw-workbench-brief-link" key={link.href}
                        href={link.href} target="_blank" rel="noopener noreferrer">
                        {link.label}
                      </a>
                    ))}
                  </div>
                </li>
              );
            })}
          </ul>
        ) : !briefError ? (
          <Empty description="今天还没有晨报">
            <Button type="primary" onClick={() => navigate('/projects')}>
              去项目投递
            </Button>
          </Empty>
        ) : null}
        {briefError ? (
          <Alert
            className="sw-workbench-brief-warning"
            type="warning"
            showIcon
            title={briefError}
            description={briefItems.length ? '已保留上次加载的安排。' : undefined}
            action={
              <Button size="small" aria-label="重试刷新晨报"
                loading={briefLoading} onClick={() => void loadBriefs()}>重试</Button>
            }
          />
        ) : null}
        {/* 未归类 / 已隔离：接不上就只显示占位，不在卡片里报错 */}
        <div
          style={{
            marginTop: 12,
            display: 'flex',
            flexDirection: 'column',
            gap: 4,
          }}
        >
          {intakeLoading ? (
            <Typography.Text type="secondary">
              正在统计未归类…
            </Typography.Text>
          ) : (
            <Tooltip title={INTAKE_SCOPE_HINT}>
              <Typography.Text type="secondary" style={{ cursor: 'help' }}>
                未归类：
                <Link to="/emails?ungrouped=1">
                  {intakeNumber(intake.emails)} 封邮件
                </Link>{' '}
                /{' '}
                <Link to="/projects">
                  {intakeNumber(intake.files)} 个待补文件
                </Link>
                ，
                {intake.isolated === null
                  ? '本机隔离（仅本机可见）'
                  : `本机隔离 ${intake.isolated} 个`}
              </Typography.Text>
            </Tooltip>
          )}
          {/* 失败 / 截断只在这一行提示，不影响今日安排等其它内容 */}
          {!intakeLoading && intakeError && (
            <Typography.Text type="warning">{intakeError}</Typography.Text>
          )}
          {intake.weekZero.length > 0 && (
            <Typography.Text type="secondary">
              本周 0 新事实：{intake.weekZero.slice(0, 3).join('、')}
              {intake.weekZero.length > 3
                ? ` 等 ${intake.weekZero.length} 个项目`
                : ''}
              。按 SOP 周五清一遍未归类，缺料就转发到项目邮箱 inbox+&lt;编码&gt;@，别让夜里空转。
            </Typography.Text>
          )}
        </div>
      </Card>
      <Card
        variant="borderless"
        className="sw-workbench-sync"
        title="今日交接"
        extra={
          <Typography.Text type="secondary">
            18:30 检查项目资料是否够晚上接着干
          </Typography.Text>
        }
      >
        {syncLoading ? (
          <Skeleton active paragraph={{ rows: 2 }} />
        ) : syncError ? (
          <Alert
            type="warning"
            showIcon
            message="交接结果没加载出来"
            description={syncError}
            action={
              <Button size="small" aria-label="重试交接检查" onClick={() => void loadSyncChecks()}>
                重试
              </Button>
            }
          />
        ) : syncRows.length ? (
          <ul className="sw-recent-list">
            {syncRows.map((run) => {
              const summary = parseSyncCheckSummary(run.summary);
              const summaryState = summary.state;
              // 真实 RUNNING 优先于上一次失败摘要；只有 PENDING 才保留“可重试失败”提示。
              const running = run.status === 'RUNNING';
              const retryable = run.status === 'PENDING' && summaryState === 'RETRYABLE';
              const pending = run.status === 'PENDING' && !retryable;
              const ready = run.status === 'SUCCEEDED' && summaryState === 'READY';
              const needsInput = run.status === 'SUCCEEDED' && summaryState === 'NEED_INPUT';
              const inProgress = running || pending;
              const tone =
                inProgress
                  ? 'processing'
                  : ready
                    ? 'success'
                    : needsInput || retryable
                      ? 'warning'
                      : 'error';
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
                <li className="sw-recent-item" key={run.id}>
                  <div className="sw-recent-meta">
                    <Typography.Text strong>
                      {run.projectId
                        ? projectNames[run.projectId] || `项目 #${run.projectId}`
                        : '项目'}
                    </Typography.Text>
                    <Typography.Text type="secondary">{nextStep}</Typography.Text>
                  </div>
                  <Space size={8}>
                    <Tag color={tone}>{text}</Tag>
                    {needsInput && (
                      <Button
                        size="small"
                        type="primary"
                        ghost
                        onClick={() => navigate('/projects')}
                      >
                        去补资料
                      </Button>
                    )}
                  </Space>
                </li>
              );
            })}
          </ul>
        ) : (
          <Empty description="今天还没有下班同步结果">
            <Button type="primary" onClick={() => navigate('/projects')}>
              去项目投递
            </Button>
          </Empty>
        )}
      </Card>
      <Card
        variant="borderless"
        className="sw-workbench-review"
        title="待我评审"
        extra={
          <Typography.Text type="secondary">
            夜间产出的方案/补丁等，拍板后才会回流
          </Typography.Text>
        }
      >
        {reviewLoading ? (
          <Skeleton active paragraph={{ rows: 3 }} />
        ) : reviewError ? (
          <Alert
            type="warning"
            showIcon
            message="评审队列没加载出来"
            description={reviewError}
            action={
              <Button size="small" onClick={() => void loadReviews()}>
                重试
              </Button>
            }
          />
        ) : reviews.length ? (
          <ul className="sw-recent-list">
            {reviews.slice(0, 5).map((artifact) => (
              <li className="sw-recent-item" key={artifact.id}>
                <div className="sw-recent-meta">
                  <Typography.Link
                      className="sw-artifact-title"
                    strong
                      onClick={() => setDetail(artifact)}
                    >
                      {artifact.title}
                  </Typography.Link>
                  <Tag color="blue">
                    {artifactKindLabel[artifact.kind || ''] ||
                      artifact.kind ||
                      '制品'}
                  </Tag>
                </div>
                <Space size={4}>
                  <Button
                    size="small"
                    type="primary"
                    ghost
                    loading={decidingId === artifact.id}
                    onClick={() => void decideArtifact(artifact, true)}
                  >
                    通过
                  </Button>
                  <Button
                    size="small"
                    type="text"
                    danger
                    onClick={() => {
                      setRejectTarget(artifact);
                      setRejectReason('');
                    }}
                  >
                    驳回
                  </Button>
                </Space>
              </li>
            ))}
          </ul>
        ) : (
          <Empty description="夜间产出的草稿先存项目里（DRAFT），送审后才会出现在这里">
            <Button onClick={() => navigate('/projects')}>去项目看看</Button>
          </Empty>
        )}
          {approved.length ? (
          <div style={{ marginTop: 12 }}>
            <Typography.Text type="secondary">
              已通过待采纳（采纳后回写为项目事实）
            </Typography.Text>
            <ul className="sw-recent-list">
              {approved.slice(0, 5).map((artifact) => (
                <li
                  className="sw-recent-item"
                  key={`approved-${artifact.id}`}
                >
                  <div className="sw-recent-meta">
                    <Typography.Link
                      className="sw-artifact-title"
                        strong
                        onClick={() => setDetail(artifact)}
                      >
                      {artifact.title}
                    </Typography.Link>
                    <Tag color="green">已通过</Tag>
                  </div>
                  <Button
                    size="small"
                    type="primary"
                    loading={applyingId === artifact.id}
                    onClick={() => void applyArtifact(artifact)}
                  >
                    采纳落地
                  </Button>
                </li>
              ))}
            </ul>
          </div>
        ) : null}
      </Card>
      <div className="sw-workbench-kpis">
        {kpis.map((stat) => (
          <Link className="sw-workbench-kpi" to={stat.to} key={stat.label}>
            <Statistic
              title={stat.label}
              value={loading ? '-' : stat.value}
              styles={{ content: { color: stat.color } }}
            />
            <Typography.Text type="secondary">{stat.note}</Typography.Text>
          </Link>
        ))}
      </div>
      <div className="sw-workbench-grid">
        <section className="sw-workbench-main" aria-label="待办队列">
          <Card
            variant="borderless"
            title="需求推进"
            extra={
              <Link to="/requirements">
                全部需求 <ArrowRightOutlined />
              </Link>
            }
          >
            {loading ? (
              <Skeleton active paragraph={{ rows: 5 }} />
            ) : data.requirements.length ? (
              <ul className="sw-recent-list">
                {data.requirements.slice(0, 6).map((item) => (
                  <li className="sw-recent-item" key={String(item.id)}>
                    <div className="sw-recent-meta">
                      <Link
                        className="sw-recent-title"
                        to={`/requirements?id=${item.id}`}
                      >
                        {item.title}
                      </Link>
                      <Typography.Text type="secondary">
                        {item.reqNo || `REQ-${item.id}`} ·{' '}
                        {item.projectName || item.project || '未关联项目'} ·{' '}
                        {item.owner || '未分配'}
                      </Typography.Text>
                    </div>
                    <Tag color={reqTone(item.status)}>
                      {item.status || '未设置'}
                    </Tag>
                  </li>
                ))}
              </ul>
            ) : (
              <Empty description="暂无需求数据" />
            )}
          </Card>
          <Card
            variant="borderless"
            title="大事儿风险"
            extra={
              <Link to="/key-matters">
                大事儿管理 <ArrowRightOutlined />
              </Link>
            }
          >
            {loading ? (
              <Skeleton active paragraph={{ rows: 4 }} />
            ) : data.matters.length ? (
              <ul className="sw-recent-list">
                {data.matters
                  .filter((item) =>
                    riskMatter.includes(String(item.status || '')),
                  )
                  .concat(
                    data.matters.filter(
                      (item) => !riskMatter.includes(String(item.status || '')),
                    ),
                  )
                  .slice(0, 5)
                  .map((item) => (
                    <li className="sw-recent-item" key={String(item.id)}>
                      <div className="sw-recent-meta">
                        <Link className="sw-recent-title" to="/key-matters">
                          {String(item.title || '未命名事项')}
                        </Link>
                        <Typography.Text type="secondary">
                          {String(item.ownerName || '未指定负责人')} · 进度{' '}
                          {Number(item.progress || 0)}%
                        </Typography.Text>
                      </div>
                      <Tag color={matterTone(String(item.status || ''))}>
                        {String(item.status || '未设置')}
                      </Tag>
                    </li>
                  ))}
              </ul>
            ) : (
              <Empty description="暂无大事儿" />
            )}
          </Card>
          <Card
            variant="borderless"
            title="商机跟进"
            extra={
              <Link to="/opportunities">
                线索商机 <ArrowRightOutlined />
              </Link>
            }
          >
            {loading ? (
              <Skeleton active paragraph={{ rows: 4 }} />
            ) : data.opportunities.length ? (
              <ul className="sw-recent-list">
                {data.opportunities.slice(0, 5).map((item) => (
                  <li className="sw-recent-item" key={item.id}>
                    <div className="sw-recent-meta">
                      <Link className="sw-recent-title" to="/opportunities">
                        {item.name}
                      </Link>
                      <Typography.Text type="secondary">
                        {item.customer || '未填写客户'} ·{' '}
                        {item.nextFollowUp || '待安排跟进'}
                      </Typography.Text>
                    </div>
                    <Tag color={oppTone(item.status)}>{item.status}</Tag>
                  </li>
                ))}
              </ul>
            ) : (
              <Empty description="暂无商机" />
            )}
          </Card>
        </section>
        <aside className="sw-workbench-aside" aria-label="快捷入口">
          <Card variant="borderless" className="sw-workbench-welcome">
            <Typography.Title level={2}>今日关注</Typography.Title>
            <Typography.Paragraph type="secondary">
              本月已交付 {loading ? '—' : deliveredThisMonth} 项需求
              {openDefects ? `，进行中缺陷 ${openDefects} 项。` : '。'}
            </Typography.Paragraph>
            {attention.map((item) => (
              <div className="sw-attention-item" key={item.title}>
                <span className={`sw-attention-icon ${item.tone}`}>
                  <WarningOutlined />
                </span>
                <div>
                  <Typography.Text strong>{item.title}</Typography.Text>
                  <Typography.Paragraph type="secondary">
                    {item.text}
                  </Typography.Paragraph>
                  <Link to={item.to}>{item.action}</Link>
                </div>
              </div>
            ))}
          </Card>
          <Card variant="borderless" title="功能入口">
            <div className="sw-workbench-shortcuts">
              {shortcuts.map((item) => (
                <Link
                  className="sw-workbench-shortcut"
                  to={item.to}
                  key={item.to}
                >
                  <span aria-hidden>{item.icon}</span>
                  {item.label}
                </Link>
              ))}
            </div>
          </Card>
        </aside>
        </div>
      <Drawer
        open={Boolean(detail)}
        size={760}
        destroyOnHidden
        title={detail?.title || '方案详情'}
        onClose={() => setDetail(null)}
        footer={
          detail ? (
            <div className="sw-artifact-actions">
              {detail.status === 'IN_REVIEW' && (
                <>
                  <Button
                    type="primary"
                    loading={decidingId === detail.id}
                    onClick={() => void approveFromDetail()}
                  >
                    通过
                  </Button>
                  <Button
                    type="text"
                    danger
                    loading={decidingId === detail.id}
                    onClick={() => {
                      setRejectTarget(detail);
                      setRejectReason('');
                    }}
                  >
                    驳回
                  </Button>
                </>
              )}
              {detail.status === 'APPROVED' && (
                <Button
                  type="primary"
                  loading={applyingId === detail.id}
                  onClick={() => void applyFromDetail()}
                >
                  采纳落地
                </Button>
              )}
              <Button onClick={() => setDetail(null)}>关闭</Button>
            </div>
          ) : null
        }
      >
        {detail && (
          <div className="sw-artifact-detail">
            <Space size={8} wrap>
              <Tag color="blue">
                {artifactKindLabel[detail.kind || ''] ||
                  detail.kind ||
                  '制品'}
              </Tag>
              <Tag color={artifactStatusTone[detail.status || ''] || 'default'}>
                {artifactStatusLabel[detail.status || ''] ||
                  detail.status ||
                  '未知状态'}
              </Tag>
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
            {detail.rejectReason && (
              <Alert
                className="sw-artifact-reject"
                type="error"
                showIcon
                message="驳回原因"
                description={detail.rejectReason}
              />
            )}
            <Typography.Title level={5} className="sw-artifact-heading">
              正文
            </Typography.Title>
            {detail.content?.trim() ? (
              <div className="sw-artifact-content">{detail.content}</div>
            ) : (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description="（没有正文）"
              />
            )}
            <Typography.Title level={5} className="sw-artifact-heading">
              {detailEvidence.length ? `证据（${detailEvidence.length}）` : '证据'}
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
                              ? dayjs(fact.happenedAt).format('YYYY-MM-DD HH:mm')
                              : '时间未知'}
                          </span>
                          {fact.sourceRef && isHttpUrl(fact.sourceRef) && (
                            <a
                              href={fact.sourceRef}
                              target="_blank"
                              rel="noreferrer"
                            >
                              查看原文
                            </a>
                          )}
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
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description="（没有证据）"
              />
            )}
          </div>
        )}
      </Drawer>
      <Modal
        open={Boolean(rejectTarget)}
        title={`驳回：${rejectTarget?.title || ''}`}
        okText="确认驳回"
        okButtonProps={{ danger: true }}
        cancelText="取消"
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
    </div>
  );
}
