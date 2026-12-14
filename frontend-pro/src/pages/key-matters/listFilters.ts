export type KeyMatterSortMode = "default" | "planned_asc" | "planned_desc";

export function matchesStatusSelection(
  matterStatus: unknown,
  selectedStatuses: string[]
): boolean {
  if (!selectedStatuses || selectedStatuses.length === 0) {
    return true;
  }
  return selectedStatuses.includes(String(matterStatus || ""));
}

export function sortKeyMatters<T extends { plannedCompletionDate?: string | null }>(
  items: T[],
  sortMode: KeyMatterSortMode
): T[] {
  if (sortMode === "default") {
    return items;
  }
  const direction = sortMode === "planned_desc" ? -1 : 1;
  return items
    .map((item, index) => ({ item, index }))
    .sort((a, b) => {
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
      if (cmp !== 0) return cmp * direction;
      return a.index - b.index;
    })
    .map((entry) => entry.item);
}
