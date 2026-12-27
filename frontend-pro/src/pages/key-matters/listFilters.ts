export type KeyMatterSortMode =
  | 'default'
  | 'planned_asc'
  | 'planned_desc'
  | 'priority_asc'
  | 'progress_asc'
  | 'progress_desc'
  | 'updated_desc';

export type WeeklyStatusFilter = '' | 'updated' | 'pending';
export type DeadlineScopeFilter = '' | 'overdue' | 'due_soon';

export const DUE_SOON_WINDOW_DAYS = 7;
export const DEFAULT_DUE_SOON_LEAD_DAYS = 3;
export const EXCLUDED_DEADLINE_STATUSES = new Set(['已完成', '已暂停']);

const PRIORITY_RANK: Record<string, number> = { P0: 0, P1: 1, P2: 2 };

export function isValidYmd(ymd: string): boolean {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(ymd)) return false;
  const ms = Date.parse(`${ymd}T00:00:00Z`);
  return !Number.isNaN(ms) && new Date(ms).toISOString().slice(0, 10) === ymd;
}

export function extractPlainYmd(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const ymd = value.trim().slice(0, 10);
  return isValidYmd(ymd) ? ymd : null;
}

export function formatShanghaiYmd(now: Date = new Date()): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(now);
  const pick = (type: string) =>
    parts.find((part) => part.type === type)?.value || '';
  return `${pick('year')}-${pick('month')}-${pick('day')}`;
}

export function extractShanghaiYmd(value: unknown): string | null {
  if (!value) return null;
  if (value instanceof Date) {
    if (Number.isNaN(value.getTime())) return null;
    const formatted = formatShanghaiYmd(value);
    return isValidYmd(formatted) ? formatted : null;
  }
  if (typeof value !== 'string') return null;
  const raw = value.trim();
  if (!raw) return null;
  if (/^\d{4}-\d{2}-\d{2}$/.test(raw)) {
    return isValidYmd(raw) ? raw : null;
  }
  if (/([Zz]|[+-]\d{2}:?\d{2})$/.test(raw)) {
    if (!isValidYmd(raw.slice(0, 10))) return null;
    const normalized = raw.replace(/^(\d{4}-\d{2}-\d{2})\s+/, '$1T');
    const parsed = new Date(normalized);
    if (Number.isNaN(parsed.getTime())) return null;
    const formatted = formatShanghaiYmd(parsed);
    return isValidYmd(formatted) ? formatted : null;
  }
  if (/^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?$/.test(raw)) {
    const ymd = raw.slice(0, 10);
    return isValidYmd(ymd) ? ymd : null;
  }
  return null;
}

export function resolveDueSoonLeadDays(
  matter?: {
    startDate?: unknown;
    createdAt?: unknown;
    plannedCompletionDate?: unknown;
  } | null,
): number {
  if (!matter) return DEFAULT_DUE_SOON_LEAD_DAYS;
  const plannedYmd = extractPlainYmd(matter.plannedCompletionDate);
  if (!plannedYmd) return DEFAULT_DUE_SOON_LEAD_DAYS;
  const effectiveStart =
    extractPlainYmd(matter.startDate) ?? extractShanghaiYmd(matter.createdAt);
  if (!effectiveStart) {
    return DEFAULT_DUE_SOON_LEAD_DAYS;
  }
  const startMs = Date.parse(`${effectiveStart}T00:00:00Z`);
  const plannedMs = Date.parse(`${plannedYmd}T00:00:00Z`);
  const cycleDays = Math.round((plannedMs - startMs) / 86_400_000);
  if (!Number.isFinite(cycleDays) || cycleDays < 0) {
    return DEFAULT_DUE_SOON_LEAD_DAYS;
  }
  if (cycleDays <= 1) return 0;
  if (cycleDays <= 3) return 1;
  if (cycleDays <= 7) return 2;
  if (cycleDays <= 14) return 3;
  if (cycleDays <= 30) return 5;
  return DUE_SOON_WINDOW_DAYS;
}

export function matchesStatusSelection(
  matterStatus: unknown,
  selectedStatuses: string[],
): boolean {
  if (!selectedStatuses || selectedStatuses.length === 0) {
    return true;
  }
  return selectedStatuses.includes(String(matterStatus || ''));
}

export function matchesPrioritySelection(
  matterPriority: unknown,
  selectedPriorities: string[],
): boolean {
  if (!selectedPriorities || selectedPriorities.length === 0) {
    return true;
  }
  return selectedPriorities.includes(String(matterPriority || ''));
}

export function matchesWeeklyFilter(
  matter: {
    status?: string | null;
    currentWeekUpdate?: unknown;
    currentWeekUpdated?: boolean | null;
  },
  weeklyStatus: WeeklyStatusFilter,
): boolean {
  if (!weeklyStatus) return true;
  const hasUpdate = Boolean(
    matter.currentWeekUpdate || matter.currentWeekUpdated === true,
  );
  if (weeklyStatus === 'updated') return hasUpdate;
  return matter.status !== '已完成' && !hasUpdate;
}

export function matchesDeadlineFilter(
  matter: {
    status?: string | null;
    startDate?: string | null;
    createdAt?: string | Date | null;
    plannedCompletionDate?: string | null;
  },
  deadlineScope: DeadlineScopeFilter,
  todayYmd: string,
): boolean {
  if (!deadlineScope) return true;
  if (
    EXCLUDED_DEADLINE_STATUSES.has(String(matter.status || '')) ||
    !matter.plannedCompletionDate
  ) {
    return false;
  }
  const target = extractPlainYmd(matter.plannedCompletionDate);
  if (!target || !isValidYmd(todayYmd)) return false;
  if (deadlineScope === 'overdue') {
    return target < todayYmd;
  }
  // due_soon: 按每条事项自身周期动态计算提前提醒窗口（0 ~ 7 天）
  const startMs = Date.parse(`${todayYmd}T00:00:00Z`);
  const targetMs = Date.parse(`${target}T00:00:00Z`);
  const diffDays = Math.round((targetMs - startMs) / 86_400_000);
  if (diffDays < 0 || diffDays > DUE_SOON_WINDOW_DAYS) return false;
  return diffDays <= resolveDueSoonLeadDays(matter);
}

export function sortKeyMatters<
  T extends {
    plannedCompletionDate?: string | null;
    priority?: string | null;
    progress?: number | null;
    updatedAt?: string | null;
  },
>(items: T[], sortMode: KeyMatterSortMode): T[] {
  if (sortMode === 'default') {
    return items;
  }
  return items
    .map((item, index) => ({ item, index }))
    .sort((a, b) => {
      if (sortMode === 'planned_asc' || sortMode === 'planned_desc') {
        const direction = sortMode === 'planned_desc' ? -1 : 1;
        const dateA = a.item.plannedCompletionDate
          ? String(a.item.plannedCompletionDate)
          : '';
        const dateB = b.item.plannedCompletionDate
          ? String(b.item.plannedCompletionDate)
          : '';
        if (!dateA && !dateB) return a.index - b.index;
        if (!dateA) return 1;
        if (!dateB) return -1;
        const cmp = dateA.localeCompare(dateB);
        return cmp !== 0 ? cmp * direction : a.index - b.index;
      }
      if (sortMode === 'priority_asc') {
        const rankA = PRIORITY_RANK[String(a.item.priority || '')] ?? 99;
        const rankB = PRIORITY_RANK[String(b.item.priority || '')] ?? 99;
        return rankA !== rankB ? rankA - rankB : a.index - b.index;
      }
      if (sortMode === 'progress_asc' || sortMode === 'progress_desc') {
        const direction = sortMode === 'progress_desc' ? -1 : 1;
        const progA = Number(a.item.progress ?? 0);
        const progB = Number(b.item.progress ?? 0);
        return progA !== progB
          ? (progA - progB) * direction
          : a.index - b.index;
      }
      if (sortMode === 'updated_desc') {
        const updA = a.item.updatedAt ? String(a.item.updatedAt) : '';
        const updB = b.item.updatedAt ? String(b.item.updatedAt) : '';
        if (!updA && !updB) return a.index - b.index;
        if (!updA) return 1;
        if (!updB) return -1;
        const cmp = updB.localeCompare(updA);
        return cmp !== 0 ? cmp : a.index - b.index;
      }
      return a.index - b.index;
    })
    .map((entry) => entry.item);
}
