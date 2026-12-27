import { ClockCircleOutlined, WarningOutlined } from '@ant-design/icons';
import { Button, Space, Tag, Typography } from 'antd';
import React, { useMemo } from 'react';
import {
  classifyOwnerDeadlineMatters,
  formatDeadlineCountdown,
  getShanghaiTodayYmd,
} from './deadlineReminders';
import type { DeadlineScopeFilter } from './listFilters';

export interface OwnerDeadlineBannerProps {
  rows: Array<Record<string, any>>;
  currentUserId: number;
  personalScope: 'all' | 'owned' | 'participating';
  activeDeadlineScope: DeadlineScopeFilter;
  onSelectDeadlineScope: (scope: 'overdue' | 'due_soon' | '') => void;
  onOpenMatter: (matter: Record<string, any>) => void;
  todayYmd?: string;
}

const MAX_BANNER_ITEMS = 4;

export const OwnerDeadlineBanner: React.FC<OwnerDeadlineBannerProps> = ({
  rows,
  currentUserId,
  personalScope,
  activeDeadlineScope,
  onSelectDeadlineScope,
  onOpenMatter,
  todayYmd,
}) => {
  const effectiveToday = todayYmd || getShanghaiTodayYmd();
  const summary = useMemo(
    () => classifyOwnerDeadlineMatters(rows, currentUserId, effectiveToday),
    [currentUserId, effectiveToday, rows],
  );

  if (summary.overdueCount === 0 && summary.dueSoonCount === 0) {
    return null;
  }

  const isOverdueActive =
    personalScope === 'owned' && activeDeadlineScope === 'overdue';
  const isDueSoonActive =
    personalScope === 'owned' && activeDeadlineScope === 'due_soon';
  const focusItems = [...summary.overdue, ...summary.dueSoon].slice(
    0,
    MAX_BANNER_ITEMS,
  );

  return (
    <section
      className={`sw-owner-deadline-banner ${
        summary.overdueCount > 0 ? 'is-danger' : 'is-warning'
      }`}
      aria-label="我的大事儿到期与逾期提醒"
    >
      <div className="sw-owner-deadline-top">
        <Space wrap size={[8, 6]} align="center">
          {summary.overdueCount > 0 ? (
            <WarningOutlined style={{ color: '#cf1322' }} />
          ) : (
            <ClockCircleOutlined style={{ color: '#d46b08' }} />
          )}
          <Typography.Text strong>我负责的大事儿提醒：</Typography.Text>
          {summary.overdueCount > 0 && (
            <Tag color="error" style={{ marginInlineEnd: 0 }}>
              已过期未完成 {summary.overdueCount} 条
            </Tag>
          )}
          {summary.dueSoonCount > 0 && (
            <Tag color="warning" style={{ marginInlineEnd: 0 }}>
              即将到期 {summary.dueSoonCount} 条
            </Tag>
          )}
        </Space>

        <Space wrap size={8}>
          {summary.overdueCount > 0 && (
            <Button
              size="small"
              danger
              type={isOverdueActive ? 'primary' : 'default'}
              onClick={() =>
                onSelectDeadlineScope(isOverdueActive ? '' : 'overdue')
              }
            >
              {isOverdueActive
                ? `已筛选逾期 (${summary.overdueCount})`
                : `筛选已过期未完成 (${summary.overdueCount})`}
            </Button>
          )}
          {summary.dueSoonCount > 0 && (
            <Button
              size="small"
              type={isDueSoonActive ? 'primary' : 'default'}
              onClick={() =>
                onSelectDeadlineScope(isDueSoonActive ? '' : 'due_soon')
              }
            >
              {isDueSoonActive
                ? `已筛选即将到期 (${summary.dueSoonCount})`
                : `筛选即将到期 (${summary.dueSoonCount})`}
            </Button>
          )}
          {(isOverdueActive || isDueSoonActive) && (
            <Button
              size="small"
              type="link"
              onClick={() => onSelectDeadlineScope('')}
            >
              恢复全部
            </Button>
          )}
        </Space>
      </div>

      {focusItems.length > 0 && (
        <div className="sw-owner-deadline-items">
          {focusItems.map((item) => {
            const matchedRow =
              rows.find((row) => Number(row.id) === item.id) || item;
            const isOverdue =
              item.category === 'OVERDUE' || item.overdueDays > 0;
            return (
              <button
                key={`${item.category}-${item.id}`}
                type="button"
                className={`sw-owner-deadline-chip ${
                  isOverdue ? 'is-overdue' : 'is-due-soon'
                }`}
                onClick={() => onOpenMatter(matchedRow)}
              >
                <span className="sw-owner-deadline-chip-badge">
                  {formatDeadlineCountdown(item)}
                </span>
                <span className="sw-owner-deadline-chip-title">
                  {item.title}
                </span>
              </button>
            );
          })}
        </div>
      )}
    </section>
  );
};
