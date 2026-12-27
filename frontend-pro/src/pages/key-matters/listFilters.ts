export type KeyMatterSortMode =
  | "default"
  | "planned_asc"
  | "planned_desc"
  | "priority_asc"
  | "progress_asc"
  | "progress_desc"
  | "updated_desc";

export type WeeklyStatusFilter = "" | "updated" | "pending";
export type DeadlineScopeFilter = "" | "overdue" | "due_soon";

export const DUE_SOON_WINDOW_DAYS = 7;
export const EXCLUDED_DEADLINE_STATUSES = new Set(["已完成", "已暂停"]);

const PRIORITY_RANK: Record<string, number> = { P0: 0, P1: 1, P2: 2 };

export function matchesStatusSelection(
  matterStatus: unknown,
  selectedStatuses: string[]
): boolean {
  if (!selectedStatuses || selectedStatuses.length === 0) {
    return true;
  }
  return selectedStatuses.includes(String(matterStatus || ""));
}

export function matchesPrioritySelection(
  matterPriority: unknown,
  selectedPriorities: string[]
): boolean {
  if (!selectedPriorities || selectedPriorities.length === 0) {
    return true;
  }
  return selectedPriorities.includes(String(matterPriority || ""));
}

export function matchesWeeklyFilter(
  matter: {
    status?: string | null;
    currentWeekUpdate?: unknown;
    currentWeekUpdated?: boolean | null;
  },
  weeklyStatus: WeeklyStatusFilter
): boolean {
  if (!weeklyStatus) return true;
  const hasUpdate = Boolean(
    matter.currentWeekUpdate || matter.currentWeekUpdated === true
  );
  if (weeklyStatus === "updated") return hasUpdate;
  return matter.status !== "已完成" && !hasUpdate;
}

export function matchesDeadlineFilter(
  matter: {
    status?: string | null;
    plannedCompletionDate?: string | null;
  },
  deadlineScope: DeadlineScopeFilter,
  todayYmd: string
): boolean {
  if (!deadlineScope) return true;
  if (
    EXCLUDED_DEADLINE_STATUSES.has(String(matter.status || '')) ||
    !matter.plannedCompletionDate
  ) {
    return false;
  }
  const target = String(matter.plannedCompletionDate).slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(target)) return false;
  if (deadlineScope === "overdue") {
    return target < todayYmd;
  }
  // due_soon: 今天起 7 天内（含今天）
  const startMs = Date.parse(`${todayYmd}T00:00:00Z`);
  const targetMs = Date.parse(`${target}T00:00:00Z`);
  const diffDays = Math.round((targetMs - startMs) / 86_400_000);
  return diffDays >= 0 && diffDays <= DUE_SOON_WINDOW_DAYS;
}

export function sortKeyMatters<
  T extends {
    plannedCompletionDate?: string | null;
    priority?: string | null;
    progress?: number | null;
    updatedAt?: string | null;
  }
>(items: T[], sortMode: KeyMatterSortMode): T[] {
  if (sortMode === "default") {
    return items;
  }
  return items
    .map((item, index) => ({ item, index }))
    .sort((a, b) => {
      if (sortMode === "planned_asc" || sortMode === "planned_desc") {
        const direction = sortMode === "planned_desc" ? -1 : 1;
        const dateA = a.item.plannedCompletionDate
          ? String(a.item.plannedCompletionDate)
          : "";
        const dateB = b.item.plannedCompletionDate
          ? String(b.item.plannedCompletionDate)
          : "";
        if (!dateA && !dateB) return a.index - b.index;
        if (!dateA) return 1;
        if (!dateB) return -1;
        const cmp = dateA.localeCompare(dateB);
        return cmp !== 0 ? cmp * direction : a.index - b.index;
      }
      if (sortMode === "priority_asc") {
        const rankA = PRIORITY_RANK[String(a.item.priority || "")] ?? 99;
        const rankB = PRIORITY_RANK[String(b.item.priority || "")] ?? 99;
        return rankA !== rankB ? rankA - rankB : a.index - b.index;
      }
      if (sortMode === "progress_asc" || sortMode === "progress_desc") {
        const direction = sortMode === "progress_desc" ? -1 : 1;
        const progA = Number(a.item.progress ?? 0);
        const progB = Number(b.item.progress ?? 0);
        return progA !== progB ? (progA - progB) * direction : a.index - b.index;
      }
      if (sortMode === "updated_desc") {
        const updA = a.item.updatedAt ? String(a.item.updatedAt) : "";
        const updB = b.item.updatedAt ? String(b.item.updatedAt) : "";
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
