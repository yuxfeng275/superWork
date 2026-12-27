import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import React from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import KeyMatterDeadlineReminder from '@/components/KeyMatterDeadlineReminder';
import {
  buildDeadlineReminderTokens,
  classifyOwnerDeadlineMatters,
  dismissGlobalDeadlineReminderForToday,
  formatDeadlineCountdown,
  getShanghaiTodayYmd,
  KEY_MATTERS_CHANGED_EVENT,
  KEY_MATTERS_NAVIGATE_EVENT,
  type KeyMatterDeadlineReminderResponse,
  type KeyMattersNavigateDetail,
  resolveDueSoonLeadDays,
  shouldShowGlobalDeadlineReminder,
  snoozeGlobalDeadlineReminder,
} from './deadlineReminders';
import { matchesDeadlineFilter } from './listFilters';
import { OwnerDeadlineBanner } from './OwnerDeadlineBanner';

const mockPush = vi.hoisted(() => vi.fn());
const mockInitialState = vi.hoisted(() => ({
  value: {
    currentUser: {
      id: 7,
      username: 'owner',
      realName: '负责人甲',
      role: 'DIRECTOR',
    },
    keyMatterAccess: { canAccess: true },
  } as Record<string, any>,
}));
const mockGetMyReminders = vi.hoisted(() => vi.fn());

vi.mock('@umijs/max', () => ({
  history: {
    location: { pathname: '/workbench', search: '' },
    push: mockPush,
  },
  useModel: () => ({ initialState: mockInitialState.value }),
}));

vi.mock('@/services/superwork/api', () => ({
  superworkApi: {
    getMyKeyMatterDeadlineReminders: mockGetMyReminders,
  },
}));

describe('deadlineReminders pure classification & timezone', () => {
  it('computes Shanghai YYYY-MM-DD across UTC midnight boundaries', () => {
    // UTC 2026-12-26 20:30 -> Asia/Shanghai 2026-12-27 04:30
    expect(getShanghaiTodayYmd(new Date('2026-12-26T20:30:00Z'))).toBe(
      '2026-12-27',
    );
  });

  it('filters to current owner only, excludes completed/paused/deleted, and sorts by urgency', () => {
    const today = '2026-12-27';
    const rows = [
      {
        id: 1,
        title: '逾期2天事项',
        ownerId: 7,
        priority: 'P1',
        status: '推进中',
        plannedCompletionDate: '2026-12-25',
      },
      {
        id: 2,
        title: '逾期5天P2',
        ownerId: 7,
        priority: 'P2',
        status: '有风险',
        plannedCompletionDate: '2026-12-22',
      },
      {
        id: 3,
        title: '逾期5天P0',
        ownerId: 7,
        priority: 'P0',
        status: '已阻塞',
        plannedCompletionDate: '2026-12-22',
      },
      {
        id: 4,
        title: '今日到期超短事项',
        ownerId: 7,
        priority: 'P1',
        status: '推进中',
        startDate: '2026-12-27',
        plannedCompletionDate: '2026-12-27',
      },
      {
        id: 5,
        title: '45天长周期7天后到期边界内',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        startDate: '2026-11-19',
        plannedCompletionDate: '2027-01-03',
      },
      {
        id: 6,
        title: '无起点兜底3天后到期',
        ownerId: 7,
        priority: 'P2',
        status: '推进中',
        plannedCompletionDate: '2026-12-30',
      },
      {
        id: 7,
        title: '长周期8天后超出封顶窗口',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        startDate: '2026-11-20',
        plannedCompletionDate: '2027-01-04',
      },
      {
        id: 12,
        title: '5天周期刚启动剩4天不误弹',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        startDate: '2026-12-26',
        plannedCompletionDate: '2026-12-31',
      },
      {
        id: 13,
        title: '1天周期次日到期仅当天提醒',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        startDate: '2026-12-27',
        plannedCompletionDate: '2026-12-28',
      },
      {
        id: 14,
        title: '明天才开始的未开始事项不触发',
        ownerId: 7,
        priority: 'P0',
        status: '未开始',
        startDate: '2026-12-28',
        plannedCompletionDate: '2026-12-30',
      },
      {
        id: 8,
        title: '已完成逾期不提醒',
        ownerId: 7,
        priority: 'P0',
        status: '已完成',
        plannedCompletionDate: '2026-12-20',
      },
      {
        id: 9,
        title: '已暂停今日到期不提醒',
        ownerId: 7,
        priority: 'P0',
        status: '已暂停',
        plannedCompletionDate: '2026-12-27',
      },
      {
        id: 10,
        title: '软删除逾期不提醒',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        plannedCompletionDate: '2026-12-20',
        deletedAt: '2026-12-26 10:00:00',
      },
      {
        id: 11,
        title: '他人负责逾期不提醒',
        ownerId: 18,
        priority: 'P0',
        status: '推进中',
        plannedCompletionDate: '2026-12-20',
      },
    ];

    const result = classifyOwnerDeadlineMatters(rows, 7, today);

    expect(result.overdueCount).toBe(3);
    expect(result.overdue.map((item) => item.id)).toEqual([3, 2, 1]);
    expect(formatDeadlineCountdown(result.overdue[0])).toBe('逾期 5 天');

    expect(result.dueSoonCount).toBe(3);
    expect(result.dueSoon.map((item) => item.id)).toEqual([4, 6, 5]);
    expect(result.dueSoon.map((item) => item.reminderWindowDays)).toEqual([
      0, 3, 7,
    ]);
    expect(formatDeadlineCountdown(result.dueSoon[0])).toBe('今日到期');
    expect(formatDeadlineCountdown(result.dueSoon[1])).toBe('剩余 3 天');
    expect(formatDeadlineCountdown(result.dueSoon[2])).toBe('剩余 7 天');
  });

  it('keeps reminder counts 100% aligned with listFilters due_soon & overdue across all cycle tiers', () => {
    const today = '2026-12-27';
    const corpus = [
      // 0天周期（当天到期） -> lead=0，命中
      {
        id: 1,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-12-27',
        plannedCompletionDate: '2026-12-27',
      },
      // 1天周期（剩1天） -> lead=0，不命中
      {
        id: 2,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-12-27',
        plannedCompletionDate: '2026-12-28',
      },
      // 2天周期（剩1天） -> lead=1，命中
      {
        id: 3,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-12-26',
        plannedCompletionDate: '2026-12-28',
      },
      // 3天周期（剩2天） -> lead=1，不命中
      {
        id: 4,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-12-26',
        plannedCompletionDate: '2026-12-29',
      },
      // 5天周期（剩2天） -> lead=2，命中
      {
        id: 5,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-12-24',
        plannedCompletionDate: '2026-12-29',
      },
      // 5天周期无 startDate 降级 createdAt（剩3天） -> lead=2，不命中
      {
        id: 6,
        ownerId: 7,
        status: '推进中',
        startDate: null,
        createdAt: '2026-12-25 10:00:00',
        plannedCompletionDate: '2026-12-30',
      },
      // 10天周期无 startDate 降级 createdAt（剩3天） -> lead=3，命中
      {
        id: 7,
        ownerId: 7,
        status: '推进中',
        startDate: null,
        createdAt: '2026-12-19T20:30:00Z', // 北京时间 12-20
        plannedCompletionDate: '2026-12-30',
      },
      // 20天周期（剩5天） -> lead=5，命中
      {
        id: 8,
        ownerId: 7,
        status: '有风险',
        startDate: '2026-12-12',
        plannedCompletionDate: '2027-01-01',
      },
      // 45天周期（剩7天） -> lead=7，命中
      {
        id: 9,
        ownerId: 7,
        status: '推进中',
        startDate: '2026-11-19',
        plannedCompletionDate: '2027-01-03',
      },
      // 起点晚于完成日 -> 兜底 lead=3（剩3天命中，剩4天不命中）
      {
        id: 10,
        ownerId: 7,
        status: '推进中',
        startDate: '2027-01-10',
        plannedCompletionDate: '2026-12-30',
      },
      {
        id: 11,
        ownerId: 7,
        status: '推进中',
        startDate: '2027-01-10',
        plannedCompletionDate: '2026-12-31',
      },
      // 已逾期未完成
      {
        id: 12,
        ownerId: 7,
        status: '已阻塞',
        startDate: '2026-12-20',
        plannedCompletionDate: '2026-12-25',
      },
    ];

    expect(corpus.map((item) => resolveDueSoonLeadDays(item))).toEqual([
      0, 0, 1, 1, 2, 2, 3, 5, 7, 3, 3, 2,
    ]);

    const summary = classifyOwnerDeadlineMatters(corpus, 7, today);
    const filteredDueSoonIds = corpus
      .filter((item) => matchesDeadlineFilter(item, 'due_soon', today))
      .map((item) => item.id)
      .sort((a, b) => a - b);
    const filteredOverdueIds = corpus
      .filter((item) => matchesDeadlineFilter(item, 'overdue', today))
      .map((item) => item.id)
      .sort((a, b) => a - b);

    expect(
      summary.dueSoon.map((item) => item.id).sort((a, b) => a - b),
    ).toEqual(filteredDueSoonIds);
    expect(filteredDueSoonIds).toEqual([1, 3, 5, 7, 8, 9, 10]);
    expect(
      summary.overdue.map((item) => item.id).sort((a, b) => a - b),
    ).toEqual(filteredOverdueIds);
    expect(filteredOverdueIds).toEqual([12]);
  });
});

describe('deadlineReminders frequency control', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
  });

  it('suppresses for today after dismiss, stays quiet when tasks shrink, and re-triggers on new or escalated tasks', () => {
    const today = '2026-12-27';
    const initialTokens = buildDeadlineReminderTokens({
      overdue: [{ id: 101 }],
      dueSoon: [{ id: 202 }],
    });

    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: today,
        tokens: initialTokens,
      }),
    ).toBe(true);

    dismissGlobalDeadlineReminderForToday({
      userId: 7,
      todayYmd: today,
      tokens: initialTokens,
    });

    // 同一天相同任务不再弹出
    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: today,
        tokens: initialTokens,
      }),
    ).toBe(false);

    // 负责人完成了其中一条（剩余子集）不应反向误弹
    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: today,
        tokens: buildDeadlineReminderTokens({
          overdue: [],
          dueSoon: [{ id: 202 }],
        }),
      }),
    ).toBe(false);

    // 当天出现新到期任务 -> 重新触发提示
    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: today,
        tokens: buildDeadlineReminderTokens({
          overdue: [{ id: 101 }],
          dueSoon: [{ id: 202 }, { id: 303 }],
        }),
      }),
    ).toBe(true);

    // 原即将到期任务被改期为已逾期（状态升级） -> 重新触发提示
    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: today,
        tokens: buildDeadlineReminderTokens({
          overdue: [{ id: 101 }, { id: 202 }],
          dueSoon: [],
        }),
      }),
    ).toBe(true);

    // 次日自动恢复提醒
    expect(
      shouldShowGlobalDeadlineReminder({
        userId: 7,
        todayYmd: '2026-12-28',
        tokens: initialTokens,
      }),
    ).toBe(true);
  });

  it('snoozes only within current sessionStorage and reminds again in a fresh session', () => {
    const today = '2026-12-27';
    const tokens = buildDeadlineReminderTokens({
      overdue: [],
      dueSoon: [{ id: 88 }],
    });

    snoozeGlobalDeadlineReminder({ userId: 7, todayYmd: today, tokens });
    expect(
      shouldShowGlobalDeadlineReminder({ userId: 7, todayYmd: today, tokens }),
    ).toBe(false);

    sessionStorage.clear();
    expect(
      shouldShowGlobalDeadlineReminder({ userId: 7, todayYmd: today, tokens }),
    ).toBe(true);
  });
});

describe('OwnerDeadlineBanner & KeyMatterDeadlineReminder components', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    localStorage.clear();
    sessionStorage.clear();
    window.history.replaceState({}, '', '/workbench');
    mockInitialState.value = {
      currentUser: {
        id: 7,
        username: 'owner',
        realName: '负责人甲',
        role: 'DIRECTOR',
      },
      keyMatterAccess: { canAccess: true },
    };
  });

  it('renders OwnerDeadlineBanner with counts, triggers quick filter/detail, and disappears once resolved', () => {
    const onSelectScope = vi.fn();
    const onOpenMatter = vi.fn();
    const rows = [
      {
        id: 51,
        title: '供应链对账改造',
        ownerId: 7,
        status: '有风险',
        priority: 'P0',
        plannedCompletionDate: '2026-12-24',
      },
      {
        id: 52,
        title: '年度预算评审',
        ownerId: 7,
        status: '推进中',
        priority: 'P1',
        plannedCompletionDate: '2026-12-27',
      },
    ];

    const { rerender, container } = render(
      <OwnerDeadlineBanner
        rows={rows}
        currentUserId={7}
        personalScope="all"
        activeDeadlineScope=""
        onSelectDeadlineScope={onSelectScope}
        onOpenMatter={onOpenMatter}
        todayYmd="2026-12-27"
      />,
    );

    expect(screen.getByText('已过期未完成 1 条')).toBeTruthy();
    expect(screen.getByText('即将到期 1 条')).toBeTruthy();
    expect(screen.getByText('逾期 3 天')).toBeTruthy();
    expect(screen.getByText('今日到期')).toBeTruthy();

    fireEvent.click(screen.getByText('筛选已过期未完成 (1)'));
    expect(onSelectScope).toHaveBeenCalledWith('overdue');

    fireEvent.click(screen.getByText('供应链对账改造'));
    expect(onOpenMatter).toHaveBeenCalledWith(rows[0]);

    // 全部处理完成（或暂停）后自动消失
    rerender(
      <OwnerDeadlineBanner
        rows={[
          { ...rows[0], status: '已完成' },
          { ...rows[1], status: '已暂停' },
        ]}
        currentUserId={7}
        personalScope="all"
        activeDeadlineScope=""
        onSelectDeadlineScope={onSelectScope}
        onOpenMatter={onOpenMatter}
        todayYmd="2026-12-27"
      />,
    );
    expect(container.firstChild).toBeNull();
  });

  it('silently skips global reminder when current user has no key-matter access', () => {
    mockInitialState.value = {
      currentUser: {
        id: 9,
        username: 'guest',
        realName: '无权限用户',
        role: 'MEMBER',
      },
      keyMatterAccess: { canAccess: false },
    };

    const { container } = render(<KeyMatterDeadlineReminder />);

    expect(container.firstChild).toBeNull();
    expect(mockGetMyReminders).not.toHaveBeenCalled();
  });

  it('shows global reminder, navigates to detail/filter, and re-opens when a new task appears after dismissToday', async () => {
    const firstPayload: KeyMatterDeadlineReminderResponse = {
      today: '2026-12-27',
      dueSoonWindowDays: 7,
      overdueCount: 1,
      dueSoonCount: 1,
      overdue: [
        {
          id: 91,
          title: '核心结算迁移',
          projectName: '财务数字化',
          priority: 'P0',
          status: '已阻塞',
          progress: 60,
          plannedCompletionDate: '2026-12-25',
          category: 'OVERDUE',
          overdueDays: 2,
          remainingDays: 0,
        },
      ],
      dueSoon: [
        {
          id: 92,
          title: 'Q1经营目标对齐',
          projectName: null,
          priority: 'P1',
          status: '推进中',
          progress: 75,
          plannedCompletionDate: '2026-12-29',
          category: 'DUE_SOON',
          overdueDays: 0,
          remainingDays: 2,
        },
      ],
    };
    mockGetMyReminders.mockResolvedValueOnce(firstPayload);

    render(<KeyMatterDeadlineReminder />);

    expect(await screen.findByText('大事儿到期与逾期提醒')).toBeTruthy();
    expect(screen.getByText('已过期未完成 1 条')).toBeTruthy();
    expect(screen.getByText('即将到期 1 条')).toBeTruthy();
    expect(screen.getByText('即将到期（按事项周期提醒）')).toBeTruthy();
    expect(screen.queryByText(/7\s*天内/)).toBeNull();
    expect(screen.getByText('逾期 2 天')).toBeTruthy();
    expect(screen.getByText('剩余 2 天')).toBeTruthy();

    // 点击「今日不再弹出」后关闭
    fireEvent.click(screen.getByText('今日不再弹出'));
    expect(screen.queryByText('大事儿到期与逾期提醒')).toBeNull();

    // 同一天新增一条即将到期任务后触发刷新，重新弹出
    mockGetMyReminders.mockResolvedValueOnce({
      ...firstPayload,
      dueSoonCount: 2,
      dueSoon: [
        {
          id: 93,
          title: '新增紧急交付验收',
          projectName: '大客户专线',
          priority: 'P0',
          status: '推进中',
          progress: 30,
          plannedCompletionDate: '2026-12-27',
          category: 'DUE_SOON',
          overdueDays: 0,
          remainingDays: 0,
        },
        ...firstPayload.dueSoon,
      ],
    });
    await act(async () => {
      window.dispatchEvent(new CustomEvent(KEY_MATTERS_CHANGED_EVENT));
    });

    await waitFor(() => {
      expect(screen.getByText('新增紧急交付验收')).toBeTruthy();
    });

    // 点击单条直达 /key-matters?matterId=93
    fireEvent.click(screen.getByText('新增紧急交付验收'));
    expect(mockPush).toHaveBeenCalledWith('/key-matters?matterId=93');

    // 新会话下点击「即将到期 (2)」跳转至本人即将到期筛选列表
    sessionStorage.clear();
    localStorage.clear();
    mockGetMyReminders.mockResolvedValueOnce({
      ...firstPayload,
      dueSoonCount: 2,
      dueSoon: [
        {
          id: 93,
          title: '新增紧急交付验收',
          projectName: '大客户专线',
          priority: 'P0',
          status: '推进中',
          progress: 30,
          plannedCompletionDate: '2026-12-27',
          category: 'DUE_SOON',
          overdueDays: 0,
          remainingDays: 0,
        },
        ...firstPayload.dueSoon,
      ],
    });
    render(<KeyMatterDeadlineReminder />);
    fireEvent.click(await screen.findByText('即将到期 (2)'));
    expect(mockPush).toHaveBeenLastCalledWith(
      '/key-matters?scope=owned&deadline=due_soon&sort=planned_asc',
    );
  });

  it('restores global reminder automatically on the next day even in a long-lived open tab', async () => {
    const day1Payload: KeyMatterDeadlineReminderResponse = {
      today: '2026-12-27',
      dueSoonWindowDays: 7,
      overdueCount: 1,
      dueSoonCount: 0,
      overdue: [
        {
          id: 108,
          title: '跨午夜常驻标签页恢复验证',
          projectName: '技术底座',
          priority: 'P0',
          status: '有风险',
          progress: 50,
          plannedCompletionDate: '2026-12-25',
          category: 'OVERDUE',
          overdueDays: 2,
          remainingDays: 0,
        },
      ],
      dueSoon: [],
    };
    mockGetMyReminders.mockResolvedValueOnce(day1Payload);

    render(<KeyMatterDeadlineReminder />);
    expect(await screen.findByText('跨午夜常驻标签页恢复验证')).toBeTruthy();

    fireEvent.click(screen.getByText('今日不再弹出'));
    expect(screen.queryByText('跨午夜常驻标签页恢复验证')).toBeNull();

    // 标签页未关闭跨过午夜到次日 2026-12-28，同一任务应重新弹出提醒
    mockGetMyReminders.mockResolvedValueOnce({
      ...day1Payload,
      today: '2026-12-28',
      overdue: [{ ...day1Payload.overdue[0], overdueDays: 3 }],
    });
    await act(async () => {
      window.dispatchEvent(new CustomEvent(KEY_MATTERS_CHANGED_EVENT));
    });

    await waitFor(() => {
      expect(screen.getByText('跨午夜常驻标签页恢复验证')).toBeTruthy();
      expect(screen.getByText('逾期 3 天')).toBeTruthy();
    });
  });

  it('dispatches in-page navigate event without history.push when already on /key-matters', async () => {
    window.history.replaceState({}, '', '/key-matters?q=零售');
    mockGetMyReminders.mockResolvedValueOnce({
      today: '2026-12-27',
      dueSoonWindowDays: 7,
      overdueCount: 1,
      dueSoonCount: 0,
      overdue: [
        {
          id: 77,
          title: '页内直达不丢筛选参数',
          projectName: '数字零售',
          priority: 'P1',
          status: '推进中',
          progress: 40,
          plannedCompletionDate: '2026-12-24',
          category: 'OVERDUE',
          overdueDays: 3,
          remainingDays: 0,
        },
      ],
      dueSoon: [],
    } satisfies KeyMatterDeadlineReminderResponse);

    const received: KeyMattersNavigateDetail[] = [];
    const listener = (event: Event) => {
      received.push((event as CustomEvent<KeyMattersNavigateDetail>).detail);
    };
    window.addEventListener(KEY_MATTERS_NAVIGATE_EVENT, listener);
    try {
      render(<KeyMatterDeadlineReminder />);
      expect(await screen.findByText('页内直达不丢筛选参数')).toBeTruthy();

      fireEvent.click(screen.getByText('页内直达不丢筛选参数'));
      expect(mockPush).not.toHaveBeenCalled();
      expect(received).toEqual([{ matterId: 77 }]);
      expect(window.location.search).toBe('?q=%E9%9B%B6%E5%94%AE');
    } finally {
      window.removeEventListener(KEY_MATTERS_NAVIGATE_EVENT, listener);
    }
  });
});
