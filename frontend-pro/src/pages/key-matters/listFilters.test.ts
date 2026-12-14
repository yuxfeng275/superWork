import { describe, expect, it } from "vitest";
import { matchesStatusSelection, sortKeyMatters } from "./listFilters";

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

describe("sortKeyMatters", () => {
  const sample = [
    { id: 1, plannedCompletionDate: "2026-12-20" },
    { id: 2, plannedCompletionDate: null },
    { id: 3, plannedCompletionDate: "2026-12-15" },
    { id: 4, plannedCompletionDate: "2026-12-15" },
    { id: 5, plannedCompletionDate: "2026-12-25" },
  ];

  it("preserves original order in default mode", () => {
    expect(sortKeyMatters(sample, "default").map((item) => item.id)).toEqual([
      1, 2, 3, 4, 5,
    ]);
  });

  it("sorts ascending by plannedCompletionDate and places empty dates last", () => {
    expect(
      sortKeyMatters(sample, "planned_asc").map((item) => item.id)
    ).toEqual([3, 4, 1, 5, 2]);
  });

  it("sorts descending by plannedCompletionDate and places empty dates last", () => {
    expect(
      sortKeyMatters(sample, "planned_desc").map((item) => item.id)
    ).toEqual([5, 1, 3, 4, 2]);
  });
});
