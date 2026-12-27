import { describe, expect, it } from 'vitest';
import {
  extractShanghaiYmd,
  matchesDeadlineFilter,
  matchesPrioritySelection,
  matchesStatusSelection,
  matchesWeeklyFilter,
  resolveDueSoonLeadDays,
  sortKeyMatters,
} from './listFilters';

describe('matchesStatusSelection', () => {
  it('matches all matters when no statuses are selected', () => {
    expect(matchesStatusSelection('推进中', [])).toBe(true);
    expect(matchesStatusSelection('已完成', [])).toBe(true);
  });

  it('matches any selected status when multiple statuses are chosen', () => {
    const selected = ['推进中', '有风险'];
    expect(matchesStatusSelection('推进中', selected)).toBe(true);
    expect(matchesStatusSelection('有风险', selected)).toBe(true);
    expect(matchesStatusSelection('已完成', selected)).toBe(false);
    expect(matchesStatusSelection(undefined, selected)).toBe(false);
  });
});

describe('matchesPrioritySelection', () => {
  it('supports multi-select priorities', () => {
    expect(matchesPrioritySelection('P2', [])).toBe(true);
    expect(matchesPrioritySelection('P0', ['P0', 'P1'])).toBe(true);
    expect(matchesPrioritySelection('P1', ['P0', 'P1'])).toBe(true);
    expect(matchesPrioritySelection('P2', ['P0', 'P1'])).toBe(false);
  });
});

describe('matchesWeeklyFilter', () => {
  it('distinguishes updated vs pending and excludes completed from pending', () => {
    const updated = { status: '推进中', currentWeekUpdate: { id: 1 } };
    const pending = { status: '有风险', currentWeekUpdate: null };
    const completed = { status: '已完成', currentWeekUpdate: null };

    expect(matchesWeeklyFilter(updated, 'updated')).toBe(true);
    expect(matchesWeeklyFilter(pending, 'updated')).toBe(false);
    expect(matchesWeeklyFilter(pending, 'pending')).toBe(true);
    expect(matchesWeeklyFilter(updated, 'pending')).toBe(false);
    expect(matchesWeeklyFilter(completed, 'pending')).toBe(false);
  });
});

describe('resolveDueSoonLeadDays & matchesDeadlineFilter', () => {
  const today = '2026-12-26';

  it('maps every cycle duration tier (0/1/2/3/5/10/20/45 days) and fallback rules accurately', () => {
    const leadFor = (cycleDays: number) => {
      const start = '2026-12-01';
      const planned = new Date(
        Date.parse(`${start}T00:00:00Z`) + cycleDays * 86_400_000,
      )
        .toISOString()
        .slice(0, 10);
      return resolveDueSoonLeadDays({
        startDate: start,
        plannedCompletionDate: planned,
      });
    };

    expect(leadFor(0)).toBe(0);
    expect(leadFor(1)).toBe(0);
    expect(leadFor(2)).toBe(1);
    expect(leadFor(3)).toBe(1);
    expect(leadFor(4)).toBe(2);
    expect(leadFor(5)).toBe(2);
    expect(leadFor(7)).toBe(2);
    expect(leadFor(8)).toBe(3);
    expect(leadFor(10)).toBe(3);
    expect(leadFor(14)).toBe(3);
    expect(leadFor(15)).toBe(5);
    expect(leadFor(20)).toBe(5);
    expect(leadFor(30)).toBe(5);
    expect(leadFor(31)).toBe(7);
    expect(leadFor(45)).toBe(7);

    // startDate 为空降级 createdAt（含跨 UTC 午夜转换 Asia/Shanghai）
    expect(extractShanghaiYmd('2026-12-21T20:30:00Z')).toBe('2026-12-22');
    expect(
      resolveDueSoonLeadDays({
        startDate: null,
        createdAt: '2026-12-21T20:30:00Z', // 北京时间 2026-12-22，到 12-27 共 5 天周期 -> 提前 2 天
        plannedCompletionDate: '2026-12-27',
      }),
    ).toBe(2);
    expect(
      resolveDueSoonLeadDays({
        startDate: null,
        createdAt: '2026-12-22 23:30:00', // 后端上海时间字符串，5 天周期 -> 提前 2 天
        plannedCompletionDate: '2026-12-27',
      }),
    ).toBe(2);

    // 无有效起点或起点晚于计划完成日 -> 兜底提前 3 天
    expect(
      resolveDueSoonLeadDays({
        startDate: null,
        createdAt: null,
        plannedCompletionDate: '2026-12-30',
      }),
    ).toBe(3);
    expect(
      resolveDueSoonLeadDays({
        startDate: '2027-01-05',
        plannedCompletionDate: '2026-12-30',
      }),
    ).toBe(3);
    expect(extractShanghaiYmd('2026-02-30T10:00:00Z')).toBeNull();
    expect(
      resolveDueSoonLeadDays({
        startDate: null,
        createdAt: '9999-12-31T20:00:00Z',
        plannedCompletionDate: '9999-12-31',
      }),
    ).toBe(3);
  });

  it('matches overdue and dynamic due_soon windows while excluding completed, paused, and unstarted items', () => {
    expect(
      matchesDeadlineFilter(
        { status: '推进中', plannedCompletionDate: '2026-12-25' },
        'overdue',
        today,
      ),
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        { status: '已完成', plannedCompletionDate: '2026-12-20' },
        'overdue',
        today,
      ),
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        { status: '已暂停', plannedCompletionDate: '2026-12-20' },
        'overdue',
        today,
      ),
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        { status: '已暂停', plannedCompletionDate: '2026-12-27' },
        'due_soon',
        today,
      ),
    ).toBe(false);

    // 5 天周期（提前 2 天）：剩 3 天不命中，剩 2 天命中
    expect(
      matchesDeadlineFilter(
        {
          status: '推进中',
          startDate: '2026-12-24',
          plannedCompletionDate: '2026-12-29',
        },
        'due_soon',
        today,
      ),
    ).toBe(false);
    expect(
      matchesDeadlineFilter(
        {
          status: '推进中',
          startDate: '2026-12-23',
          plannedCompletionDate: '2026-12-28',
        },
        'due_soon',
        today,
      ),
    ).toBe(true);

    // 未开始事项（明天才启动，3 天周期 -> lead=1，剩 4 天）绝不误命中
    expect(
      matchesDeadlineFilter(
        {
          status: '未开始',
          startDate: '2026-12-27',
          plannedCompletionDate: '2026-12-30',
        },
        'due_soon',
        today,
      ),
    ).toBe(false);

    // 长周期 45 天（提前 7 天）：7 天内命中，8 天外不命中
    expect(
      matchesDeadlineFilter(
        {
          status: '推进中',
          startDate: '2026-11-18',
          plannedCompletionDate: '2027-01-02',
        },
        'due_soon',
        today,
      ),
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        {
          status: '推进中',
          startDate: '2026-11-19',
          plannedCompletionDate: '2027-01-03',
        },
        'due_soon',
        today,
      ),
    ).toBe(false);

    // 无起点兜底（提前 3 天）：剩 3 天命中，剩 4 天不命中
    expect(
      matchesDeadlineFilter(
        { status: '推进中', plannedCompletionDate: '2026-12-29' },
        'due_soon',
        today,
      ),
    ).toBe(true);
    expect(
      matchesDeadlineFilter(
        { status: '推进中', plannedCompletionDate: '2026-12-30' },
        'due_soon',
        today,
      ),
    ).toBe(false);
  });
});

describe('sortKeyMatters', () => {
  const sample = [
    {
      id: 1,
      plannedCompletionDate: '2026-12-20',
      priority: 'P1',
      progress: 60,
      updatedAt: '2026-12-24 10:00:00',
    },
    {
      id: 2,
      plannedCompletionDate: null,
      priority: 'P0',
      progress: 20,
      updatedAt: '2026-12-26 09:00:00',
    },
    {
      id: 3,
      plannedCompletionDate: '2026-12-15',
      priority: 'P2',
      progress: 100,
      updatedAt: '2026-12-20 08:00:00',
    },
    {
      id: 4,
      plannedCompletionDate: '2026-12-15',
      priority: 'P0',
      progress: 40,
      updatedAt: null,
    },
    {
      id: 5,
      plannedCompletionDate: '2026-12-25',
      priority: 'P1',
      progress: 80,
      updatedAt: '2026-12-25 18:00:00',
    },
  ];

  it('preserves original order in default mode', () => {
    expect(sortKeyMatters(sample, 'default').map((item) => item.id)).toEqual([
      1, 2, 3, 4, 5,
    ]);
  });

  it('sorts ascending and descending by plannedCompletionDate with nulls last', () => {
    expect(
      sortKeyMatters(sample, 'planned_asc').map((item) => item.id),
    ).toEqual([3, 4, 1, 5, 2]);
    expect(
      sortKeyMatters(sample, 'planned_desc').map((item) => item.id),
    ).toEqual([5, 1, 3, 4, 2]);
  });

  it('sorts by priority P0 -> P1 -> P2 stably', () => {
    expect(
      sortKeyMatters(sample, 'priority_asc').map((item) => item.id),
    ).toEqual([2, 4, 1, 5, 3]);
  });

  it('sorts by progress asc and desc', () => {
    expect(
      sortKeyMatters(sample, 'progress_asc').map((item) => item.id),
    ).toEqual([2, 4, 1, 5, 3]);
    expect(
      sortKeyMatters(sample, 'progress_desc').map((item) => item.id),
    ).toEqual([3, 5, 1, 4, 2]);
  });

  it('sorts by updatedAt desc with nulls last', () => {
    expect(
      sortKeyMatters(sample, 'updated_desc').map((item) => item.id),
    ).toEqual([2, 5, 1, 3, 4]);
  });
});
