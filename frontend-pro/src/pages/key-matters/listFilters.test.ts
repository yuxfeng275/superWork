import { describe, expect, it } from "vitest";
import {
  matchesDeadlineFilter,
  matchesPrioritySelection,
  matchesStatusSelection,
  matchesWeeklyFilter,
  sortKeyMatters,
} from "./listFilters";

describe("matchesStatusSelection", () => {
  it("matches all matters when no statuses are selected", () => {
    expect(matchesStatusSelection("推进中", [])).toBe(true);
    expect(matchesStatusSelection("已完成", [])).toBe(true);
  });

  it("matches any selected status when multiple statuses are chosen", () => {
    const selected = ["推进中", "有风险"];
    expect(matchesStatusSelection("推进中", selected)).toBe(true);
    expect(matchesStatusSelection("有风险", selected)).toBe(true);
    expect(matchesStatusSelection("已完成", selected)).toBe(false);
    expect(matchesStatusSelection(undefined, selected)).toBe(false);
  });
});

describe("matchesPrioritySelection", () => {
  it("supports multi-select priorities", () => {
    expect(matchesPrioritySelection("P2", [])).toBe(true);
    expect(matchesPrioritySelection("P0", ["P0", "P1"])).toBe(true);
    expect(matchesPrioritySelection("P1", ["P0", "P1"])).toBe(true);
    expect(matchesPrioritySelection("P2", ["P0", "P1"])).toBe(false);
  });
});

describe("matchesWeeklyFilter", () => {
  it("distinguishes updated vs pending and excludes completed from pending", () => {
    const updated = { status: "推进中", currentWeekUpdate: { id: 1 } };
    const pending = { status: "有风险", currentWeekUpdate: null };
    const completed = { status: "已完成", currentWeekUpdate: null };

    expect(matchesWeeklyFilter(updated, "updated")).toBe(true);
    expect(matchesWeeklyFilter(pending, "updated")).toBe(false);
    expect(matchesWeeklyFilter(pending, "pending")).toBe(true);
    expect(matchesWeeklyFilter(updated, "pending")).toBe(false);
    expect(matchesWeeklyFilter(completed, "pending")).toBe(false);
  });
});

describe("matchesDeadlineFilter", () => {
  const today = "2026-12-26";

  it("matches overdue and due_soon within 7 days, ignoring completed and paused", () => {
    expect(
      matchesDeadlineFilter(
        { status: "推进中", plannedCompletionDate: "2026-12-25" },
        "overdue",
        today
      )
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        { status: "已完成", plannedCompletionDate: "2026-12-20" },
        "overdue",
        today
      )
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        { status: "已暂停", plannedCompletionDate: "2026-12-20" },
        "overdue",
        today
      )
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        { status: "已暂停", plannedCompletionDate: "2026-12-27" },
        "due_soon",
        today
      )
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        { status: "推进中", plannedCompletionDate: "2026-12-26" },
        "due_soon",
        today
      )
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        { status: "推进中", plannedCompletionDate: "2027-01-02" },
        "due_soon",
        today
      )
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        { status: "推进中", plannedCompletionDate: "2027-01-03" },
        "due_soon",
        today
      )
    ).toBe(false);
  });
});

describe("sortKeyMatters", () => {
  const sample = [
    {
      id: 1,
      plannedCompletionDate: "2026-12-20",
      priority: "P1",
      progress: 60,
      updatedAt: "2026-12-24 10:00:00",
    },
    {
      id: 2,
      plannedCompletionDate: null,
      priority: "P0",
      progress: 20,
      updatedAt: "2026-12-26 09:00:00",
    },
    {
      id: 3,
      plannedCompletionDate: "2026-12-15",
      priority: "P2",
      progress: 100,
      updatedAt: "2026-12-20 08:00:00",
    },
    {
      id: 4,
      plannedCompletionDate: "2026-12-15",
      priority: "P0",
      progress: 40,
      updatedAt: null,
    },
    {
      id: 5,
      plannedCompletionDate: "2026-12-25",
      priority: "P1",
      progress: 80,
      updatedAt: "2026-12-25 18:00:00",
    },
  ];

  it("preserves original order in default mode", () => {
    expect(sortKeyMatters(sample, "default").map((item) => item.id)).toEqual([
      1, 2, 3, 4, 5,
    ]);
  });

  it("sorts ascending and descending by plannedCompletionDate with nulls last", () => {
    expect(
      sortKeyMatters(sample, "planned_asc").map((item) => item.id)
    ).toEqual([3, 4, 1, 5, 2]);
    expect(
      sortKeyMatters(sample, "planned_desc").map((item) => item.id)
    ).toEqual([5, 1, 3, 4, 2]);
  });

  it("sorts by priority P0 -> P1 -> P2 stably", () => {
    expect(
      sortKeyMatters(sample, "priority_asc").map((item) => item.id)
    ).toEqual([2, 4, 1, 5, 3]);
  });

  it("sorts by progress asc and desc", () => {
    expect(
      sortKeyMatters(sample, "progress_asc").map((item) => item.id)
    ).toEqual([2, 4, 1, 5, 3]);
    expect(
      sortKeyMatters(sample, "progress_desc").map((item) => item.id)
    ).toEqual([3, 5, 1, 4, 2]);
  });

  it("sorts by updatedAt desc with nulls last", () => {
    expect(
      sortKeyMatters(sample, "updated_desc").map((item) => item.id)
    ).toEqual([2, 5, 1, 3, 4]);
  });
});
