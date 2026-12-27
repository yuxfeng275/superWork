import type {
  KeyMatterDeadlineCategory,
  KeyMatterDeadlineReminderItem,
  KeyMatterDeadlineReminderResponse,
} from '@/services/superwork/api';
import {
  DEFAULT_DUE_SOON_LEAD_DAYS,
  DUE_SOON_WINDOW_DAYS,
  EXCLUDED_DEADLINE_STATUSES,
  extractPlainYmd,
  extractShanghaiYmd,
  formatShanghaiYmd,
  isValidYmd,
  resolveDueSoonLeadDays,
} from './listFilters';

export type {
  KeyMatterDeadlineCategory,
  KeyMatterDeadlineReminderItem,
  KeyMatterDeadlineReminderResponse,
};
export {
  DEFAULT_DUE_SOON_LEAD_DAYS,
  extractShanghaiYmd,
  resolveDueSoonLeadDays,
};

export const KEY_MATTERS_CHANGED_EVENT = 'sw:key-matters-changed';
export const KEY_MATTERS_NAVIGATE_EVENT = 'sw:key-matters-navigate';

export interface KeyMattersNavigateDetail {
  matterId?: number;
  deadlineScope?: 'overdue' | 'due_soon';
}

const DISMISS_KEY_PREFIX = 'sw:km-deadline-dismiss:';
const SNOOZE_KEY_PREFIX = 'sw:km-deadline-snooze:';
const PRIORITY_RANK: Record<string, number> = { P0: 0, P1: 1, P2: 2 };

export function getShanghaiTodayYmd(now: Date = new Date()): string {
  return formatShanghaiYmd(now);
}

export function formatDeadlineCountdown(
  item: Pick<
    KeyMatterDeadlineReminderItem,
    'category' | 'overdueDays' | 'remainingDays'
  >,
): string {
  if (item.category === 'OVERDUE' || item.overdueDays > 0) {
    return `逾期 ${item.overdueDays} 天`;
  }
  if (item.remainingDays <= 0) {
    return '今日到期';
  }
  return `剩余 ${item.remainingDays} 天`;
}

export function classifyOwnerDeadlineMatters(
  matters: Array<Record<string, any>>,
  ownerId: number,
  todayYmd: string = getShanghaiTodayYmd(),
): KeyMatterDeadlineReminderResponse {
  if (
    !ownerId ||
    ownerId <= 0 ||
    !Array.isArray(matters) ||
    !matters.length ||
    !isValidYmd(todayYmd)
  ) {
    return {
      today: todayYmd,
      dueSoonWindowDays: DUE_SOON_WINDOW_DAYS,
      overdueCount: 0,
      dueSoonCount: 0,
      overdue: [],
      dueSoon: [],
    };
  }

  const todayMs = Date.parse(`${todayYmd}T00:00:00Z`);
  const overdue: KeyMatterDeadlineReminderItem[] = [];
  const dueSoon: KeyMatterDeadlineReminderItem[] = [];

  for (const matter of matters) {
    if (!matter || matter.deletedAt) continue;
    if (Number(matter.ownerId) !== Number(ownerId)) continue;
    const status = String(matter.status || '');
    if (EXCLUDED_DEADLINE_STATUSES.has(status)) continue;
    const targetYmd = extractPlainYmd(matter.plannedCompletionDate);
    if (!targetYmd) continue;

    const targetMs = Date.parse(`${targetYmd}T00:00:00Z`);
    const diffDays = Math.round((targetMs - todayMs) / 86_400_000);
    if (diffDays > DUE_SOON_WINDOW_DAYS) continue;
    const reminderWindowDays = resolveDueSoonLeadDays(matter);
    if (diffDays >= 0 && diffDays > reminderWindowDays) continue;

    const id = Number(matter.id);
    if (!Number.isFinite(id)) continue;

    if (diffDays < 0) {
      overdue.push({
        id,
        title: String(matter.title || ''),
        projectName: matter.projectName ?? null,
        priority: matter.priority ?? null,
        status: status || null,
        progress:
          typeof matter.progress === 'number'
            ? matter.progress
            : Number(matter.progress ?? 0),
        plannedCompletionDate: targetYmd,
        category: 'OVERDUE',
        overdueDays: Math.abs(diffDays),
        remainingDays: 0,
        reminderWindowDays,
      });
    } else {
      dueSoon.push({
        id,
        title: String(matter.title || ''),
        projectName: matter.projectName ?? null,
        priority: matter.priority ?? null,
        status: status || null,
        progress:
          typeof matter.progress === 'number'
            ? matter.progress
            : Number(matter.progress ?? 0),
        plannedCompletionDate: targetYmd,
        category: 'DUE_SOON',
        overdueDays: 0,
        remainingDays: diffDays,
        reminderWindowDays,
      });
    }
  }

  const rankOf = (priority?: string | null) =>
    PRIORITY_RANK[String(priority || '')] ?? 99;

  overdue.sort(
    (a, b) =>
      b.overdueDays - a.overdueDays ||
      rankOf(a.priority) - rankOf(b.priority) ||
      a.id - b.id,
  );
  dueSoon.sort(
    (a, b) =>
      a.remainingDays - b.remainingDays ||
      rankOf(a.priority) - rankOf(b.priority) ||
      a.id - b.id,
  );

  return {
    today: todayYmd,
    dueSoonWindowDays: DUE_SOON_WINDOW_DAYS,
    overdueCount: overdue.length,
    dueSoonCount: dueSoon.length,
    overdue,
    dueSoon,
  };
}

export function buildDeadlineReminderTokens(
  data?: {
    overdue?: Array<{ id: number }>;
    dueSoon?: Array<{ id: number }>;
  } | null,
): string[] {
  if (!data) return [];
  const tokens = new Set<string>();
  for (const item of data.overdue || []) {
    if (Number.isFinite(Number(item.id))) {
      tokens.add(`overdue:${Number(item.id)}`);
    }
  }
  for (const item of data.dueSoon || []) {
    if (Number.isFinite(Number(item.id))) {
      tokens.add(`due_soon:${Number(item.id)}`);
    }
  }
  return Array.from(tokens).sort();
}

function readStoredTokenSet(
  store: Storage | undefined,
  key: string,
): Set<string> {
  if (!store) return new Set();
  try {
    const raw = store.getItem(key);
    if (!raw) return new Set();
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return new Set();
    return new Set(parsed.filter((item) => typeof item === 'string'));
  } catch {
    return new Set();
  }
}

function writeMergedTokenSet(
  store: Storage | undefined,
  prefix: string,
  userId: number,
  todayYmd: string,
  tokens: string[],
): void {
  if (!store || !userId || !todayYmd || !tokens.length) return;
  const targetKey = `${prefix}${userId}:${todayYmd}`;
  try {
    for (let i = store.length - 1; i >= 0; i -= 1) {
      const key = store.key(i);
      if (key?.startsWith(prefix) && !key.endsWith(`:${todayYmd}`)) {
        store.removeItem(key);
      }
    }
    const merged = readStoredTokenSet(store, targetKey);
    for (const token of tokens) {
      merged.add(token);
    }
    store.setItem(targetKey, JSON.stringify(Array.from(merged).sort()));
  } catch {
    // 浏览器隐私模式或禁用存储时静默降级，不阻断页面主流程
  }
}

function defaultStorage(
  kind: 'localStorage' | 'sessionStorage',
): Storage | undefined {
  if (typeof window === 'undefined') return undefined;
  try {
    return window[kind];
  } catch {
    return undefined;
  }
}

export function shouldShowGlobalDeadlineReminder(params: {
  userId?: number;
  todayYmd: string;
  tokens: string[];
  localStore?: Storage;
  sessionStore?: Storage;
}): boolean {
  const userId = Number(params.userId);
  if (!userId || userId <= 0 || !params.todayYmd || !params.tokens.length) {
    return false;
  }
  const localStore = params.localStore ?? defaultStorage('localStorage');
  const sessionStore = params.sessionStore ?? defaultStorage('sessionStorage');
  const dismissed = readStoredTokenSet(
    localStore,
    `${DISMISS_KEY_PREFIX}${userId}:${params.todayYmd}`,
  );
  const snoozed = readStoredTokenSet(
    sessionStore,
    `${SNOOZE_KEY_PREFIX}${userId}:${params.todayYmd}`,
  );
  return params.tokens.some(
    (token) => !dismissed.has(token) && !snoozed.has(token),
  );
}

export function snoozeGlobalDeadlineReminder(params: {
  userId?: number;
  todayYmd: string;
  tokens: string[];
  sessionStore?: Storage;
}): void {
  const userId = Number(params.userId);
  if (!userId || userId <= 0) return;
  writeMergedTokenSet(
    params.sessionStore ?? defaultStorage('sessionStorage'),
    SNOOZE_KEY_PREFIX,
    userId,
    params.todayYmd,
    params.tokens,
  );
}

export function dismissGlobalDeadlineReminderForToday(params: {
  userId?: number;
  todayYmd: string;
  tokens: string[];
  localStore?: Storage;
}): void {
  const userId = Number(params.userId);
  if (!userId || userId <= 0) return;
  writeMergedTokenSet(
    params.localStore ?? defaultStorage('localStorage'),
    DISMISS_KEY_PREFIX,
    userId,
    params.todayYmd,
    params.tokens,
  );
}
