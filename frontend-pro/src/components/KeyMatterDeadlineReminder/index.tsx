import {
  ClockCircleOutlined,
  CloseOutlined,
  WarningOutlined,
} from '@ant-design/icons';
import { history, useModel } from '@umijs/max';
import { Button, Space, Tag } from 'antd';
import React, {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import {
  buildDeadlineReminderTokens,
  dismissGlobalDeadlineReminderForToday,
  formatDeadlineCountdown,
  getShanghaiTodayYmd,
  KEY_MATTERS_CHANGED_EVENT,
  KEY_MATTERS_NAVIGATE_EVENT,
  type KeyMatterDeadlineReminderItem,
  type KeyMatterDeadlineReminderResponse,
  type KeyMattersNavigateDetail,
  shouldShowGlobalDeadlineReminder,
  snoozeGlobalDeadlineReminder,
} from '@/pages/key-matters/deadlineReminders';
import { superworkApi } from '@/services/superwork/api';
import './style.less';

const MAX_PREVIEW_PER_GROUP = 3;
const MIN_REFRESH_INTERVAL_MS = 60_000;

function isReminderExcludedPath(pathname: string): boolean {
  return (
    pathname === '/user/login' ||
    pathname === '/login' ||
    pathname === '/change-password' ||
    pathname.endsWith('/key-matters-meeting')
  );
}

function isOnKeyMattersPage(pathname: string): boolean {
  return pathname === '/key-matters' || pathname === '/key-matters/';
}

function priorityColor(priority?: string | null): string {
  if (priority === 'P0') return 'red';
  if (priority === 'P1') return 'gold';
  return 'blue';
}

const KeyMatterDeadlineReminder: React.FC = () => {
  const { initialState } = useModel('@@initialState');
  const userId = Number(initialState?.currentUser?.id || 0);
  const canAccess = initialState?.keyMatterAccess?.canAccess === true;
  const [data, setData] = useState<KeyMatterDeadlineReminderResponse | null>(
    null,
  );
  const [inMemorySnoozed, setInMemorySnoozed] = useState<Set<string>>(
    () => new Set(),
  );
  const [pathname, setPathname] = useState(() =>
    typeof window !== 'undefined' ? window.location.pathname : '/',
  );
  const lastFetchedAtRef = useRef(0);
  const requestSeqRef = useRef(0);

  useEffect(() => {
    requestSeqRef.current += 1;
    setData(null);
    setInMemorySnoozed(new Set());
    lastFetchedAtRef.current = 0;
  }, [userId]);

  useEffect(() => {
    const maybeListen = (
      history as unknown as {
        listen?: (
          cb: (update: { location: { pathname: string } }) => void,
        ) => () => void;
      }
    ).listen;
    if (typeof maybeListen !== 'function') return undefined;
    return maybeListen(({ location }) => {
      setPathname(location.pathname);
    });
  }, []);

  const fetchReminders = useCallback(async () => {
    if (
      userId <= 0 ||
      !canAccess ||
      typeof superworkApi.getMyKeyMatterDeadlineReminders !== 'function'
    ) {
      return;
    }
    const seq = ++requestSeqRef.current;
    lastFetchedAtRef.current = Date.now();
    try {
      const response = await superworkApi.getMyKeyMatterDeadlineReminders();
      if (seq === requestSeqRef.current) {
        setData(response || null);
      }
    } catch {
      // 无权限或网络抖动静默跳过，不打断负责人正常访问
    }
  }, [canAccess, userId]);

  useEffect(() => {
    if (userId <= 0 || !canAccess) return undefined;
    void fetchReminders();

    const onMattersChanged = () => {
      void fetchReminders();
    };
    const onVisibilityChange = () => {
      if (
        document.visibilityState === 'visible' &&
        Date.now() - lastFetchedAtRef.current >= MIN_REFRESH_INTERVAL_MS
      ) {
        void fetchReminders();
      }
    };
    window.addEventListener(KEY_MATTERS_CHANGED_EVENT, onMattersChanged);
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      requestSeqRef.current += 1;
      window.removeEventListener(KEY_MATTERS_CHANGED_EVENT, onMattersChanged);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [canAccess, fetchReminders, userId]);

  const todayYmd = data?.today || getShanghaiTodayYmd();
  const tokens = useMemo(() => buildDeadlineReminderTokens(data), [data]);

  const visible = useMemo(() => {
    if (!canAccess || userId <= 0 || isReminderExcludedPath(pathname)) {
      return false;
    }
    const activeTokens = tokens.filter(
      (token) => !inMemorySnoozed.has(`${todayYmd}|${token}`),
    );
    if (!activeTokens.length) return false;
    return shouldShowGlobalDeadlineReminder({
      userId,
      todayYmd,
      tokens: activeTokens,
    });
  }, [canAccess, inMemorySnoozed, pathname, todayYmd, tokens, userId]);

  if (!visible || !data) {
    return null;
  }

  const markInMemorySuppressed = () => {
    setInMemorySnoozed(
      (prev) =>
        new Set([...prev, ...tokens.map((token) => `${todayYmd}|${token}`)]),
    );
  };

  const snoozeCurrent = () => {
    snoozeGlobalDeadlineReminder({ userId, todayYmd, tokens });
    markInMemorySuppressed();
  };

  const dismissToday = () => {
    dismissGlobalDeadlineReminderForToday({ userId, todayYmd, tokens });
    markInMemorySuppressed();
  };

  const navigateToKeyMatters = (
    targetUrl: string,
    detail: KeyMattersNavigateDetail,
  ) => {
    snoozeCurrent();
    const currentPath =
      typeof window !== 'undefined' ? window.location.pathname : pathname;
    if (isOnKeyMattersPage(currentPath)) {
      window.dispatchEvent(
        new CustomEvent<KeyMattersNavigateDetail>(KEY_MATTERS_NAVIGATE_EVENT, {
          detail,
        }),
      );
      return;
    }
    history.push(targetUrl);
  };

  const renderItemRow = (item: KeyMatterDeadlineReminderItem) => {
    const isOverdue = item.category === 'OVERDUE' || item.overdueDays > 0;
    return (
      <button
        key={`${item.category}-${item.id}`}
        type="button"
        className="sw-km-global-item"
        onClick={() =>
          navigateToKeyMatters(`/key-matters?matterId=${item.id}`, {
            matterId: item.id,
          })
        }
      >
        <div className="sw-km-global-item-main">
          <div className="sw-km-global-item-title">
            <Tag
              color={priorityColor(item.priority)}
              style={{ marginInlineEnd: 0 }}
            >
              {item.priority || 'P2'}
            </Tag>
            <span>{item.title}</span>
          </div>
          <div className="sw-km-global-item-meta">
            {item.projectName || 'BU 内部事项'} · {item.status || '推进中'} ·
            计划 {item.plannedCompletionDate}
          </div>
        </div>
        <Tag
          color={
            isOverdue ? 'error' : item.remainingDays === 0 ? 'warning' : 'gold'
          }
          style={{ marginInlineEnd: 0, flexShrink: 0 }}
        >
          {formatDeadlineCountdown(item)}
        </Tag>
      </button>
    );
  };

  const hasOverdue = data.overdueCount > 0;
  const hasDueSoon = data.dueSoonCount > 0;

  return (
    <section
      className={`sw-km-global-reminder ${
        !hasOverdue ? 'is-warning-only' : ''
      }`}
      aria-label="大事儿到期与逾期提醒"
    >
      <div className="sw-km-global-header">
        <div>
          <div className="sw-km-global-title">
            {hasOverdue ? (
              <WarningOutlined style={{ color: '#ff4d4f' }} />
            ) : (
              <ClockCircleOutlined style={{ color: '#faad14' }} />
            )}
            <span>大事儿到期与逾期提醒</span>
          </div>
          <div className="sw-km-global-summary">
            {hasOverdue && (
              <Tag color="error" style={{ marginInlineEnd: 0 }}>
                已过期未完成 {data.overdueCount} 条
              </Tag>
            )}
            {hasDueSoon && (
              <Tag color="warning" style={{ marginInlineEnd: 0 }}>
                即将到期 {data.dueSoonCount} 条
              </Tag>
            )}
          </div>
        </div>
        <Button
          type="text"
          size="small"
          aria-label="稍后提醒"
          icon={<CloseOutlined />}
          onClick={snoozeCurrent}
        />
      </div>

      <div className="sw-km-global-body">
        {hasOverdue && (
          <div>
            <div className="sw-km-global-section-head">
              <span>已过期未完成（按逾期天数优先）</span>
              {data.overdueCount > MAX_PREVIEW_PER_GROUP && (
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  onClick={() =>
                    navigateToKeyMatters(
                      '/key-matters?scope=owned&deadline=overdue&sort=planned_asc',
                      { deadlineScope: 'overdue' },
                    )
                  }
                >
                  全部 {data.overdueCount} 条
                </Button>
              )}
            </div>
            <div className="sw-km-global-items">
              {data.overdue
                .slice(0, MAX_PREVIEW_PER_GROUP)
                .map((item) => renderItemRow(item))}
            </div>
          </div>
        )}

        {hasDueSoon && (
          <div>
            <div className="sw-km-global-section-head">
              <span>即将到期（{data.dueSoonWindowDays || 7} 天内）</span>
              {data.dueSoonCount > MAX_PREVIEW_PER_GROUP && (
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  onClick={() =>
                    navigateToKeyMatters(
                      '/key-matters?scope=owned&deadline=due_soon&sort=planned_asc',
                      { deadlineScope: 'due_soon' },
                    )
                  }
                >
                  全部 {data.dueSoonCount} 条
                </Button>
              )}
            </div>
            <div className="sw-km-global-items">
              {data.dueSoon
                .slice(0, MAX_PREVIEW_PER_GROUP)
                .map((item) => renderItemRow(item))}
            </div>
          </div>
        )}
      </div>

      <div className="sw-km-global-footer">
        <Space size={4}>
          <Button size="small" type="text" onClick={snoozeCurrent}>
            稍后提醒
          </Button>
          <Button size="small" type="text" onClick={dismissToday}>
            今日不再弹出
          </Button>
        </Space>
        <Space size={6}>
          {hasOverdue && (
            <Button
              size="small"
              type="primary"
              danger
              onClick={() =>
                navigateToKeyMatters(
                  '/key-matters?scope=owned&deadline=overdue&sort=planned_asc',
                  { deadlineScope: 'overdue' },
                )
              }
            >
              查看逾期 ({data.overdueCount})
            </Button>
          )}
          {hasDueSoon && (
            <Button
              size="small"
              type={hasOverdue ? 'default' : 'primary'}
              onClick={() =>
                navigateToKeyMatters(
                  '/key-matters?scope=owned&deadline=due_soon&sort=planned_asc',
                  { deadlineScope: 'due_soon' },
                )
              }
            >
              即将到期 ({data.dueSoonCount})
            </Button>
          )}
        </Space>
      </div>
    </section>
  );
};

export default KeyMatterDeadlineReminder;
