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
  shouldShowGlobalDeadlineReminder,
  snoozeGlobalDeadlineReminder,
} from './deadlineReminders';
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
        title: '今日到期事项',
        ownerId: 7,
        priority: 'P1',
        status: '推进中',
        plannedCompletionDate: '2026-12-27',
      },
      {
        id: 5,
        title: '7天后到期边界内',
        ownerId: 7,
        priority: 'P0',
        status: '未开始',
        plannedCompletionDate: '2027-01-03',
      },
      {
        id: 6,
        title: '3天后到期',
        ownerId: 7,
        priority: 'P2',
        status: '推进中',
        plannedCompletionDate: '2026-12-30',
      },
      {
        id: 7,
        title: '8天后超出窗口',
        ownerId: 7,
        priority: 'P0',
        status: '推进中',
        plannedCompletionDate: '2027-01-04',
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
    expect(formatDeadlineCountdown(result.dueSoon[0])).toBe('今日到期');
    expect(formatDeadlineCountdown(result.dueSoon[1])).toBe('剩余 3 天');
    expect(formatDeadlineCountdown(result.dueSoon[2])).toBe('剩余 7 天');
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
