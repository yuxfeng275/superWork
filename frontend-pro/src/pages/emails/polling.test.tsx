import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import EmailsPage from './index';

const api = vi.hoisted(() => ({
  getEmailAccount: vi.fn(),
  getEmailProjectGroups: vi.fn(),
  getEmailSenderCompanyGroups: vi.fn(),
  getEmailSyncStatus: vi.fn(),
  getEmailGroupingStatus: vi.fn(),
  getEmailWeComMapping: vi.fn(),
  getEmailValueMetrics: vi.fn(),
  getProjects: vi.fn(),
  getUsers: vi.fn(),
  getEmailDigest: vi.fn(),
  getEmailMessages: vi.fn(),
  startEmailSync: vi.fn(),
  startEmailGrouping: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

beforeEach(() => {
  vi.resetAllMocks();
  api.getEmailAccount.mockResolvedValue({
    configured: true,
    emailAddress: 'owner@example.test',
  });
  api.getEmailProjectGroups.mockResolvedValue([]);
  api.getEmailSenderCompanyGroups.mockResolvedValue([]);
  api.getEmailSyncStatus.mockResolvedValue({ status: 'RUNNING' });
  api.getEmailGroupingStatus.mockResolvedValue({
    status: 'RUNNING',
    total: 5,
    processed: 1,
    grouped: 1,
    ungrouped: 0,
  });
  api.getEmailWeComMapping.mockResolvedValue(undefined);
  api.getEmailValueMetrics.mockResolvedValue(undefined);
  api.getProjects.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [] });
  api.getEmailDigest.mockResolvedValue(undefined);
  api.getEmailMessages.mockResolvedValue({
    records: [],
    total: 0,
    size: 20,
    current: 1,
  });
  api.startEmailSync.mockResolvedValue({ status: 'RUNNING' });
  api.startEmailGrouping.mockResolvedValue({
    status: 'RUNNING',
    total: 5,
    processed: 0,
    grouped: 0,
    ungrouped: 0,
  });
});

afterEach(() => {
  vi.useRealTimers();
  cleanup();
});

describe('EmailsPage polling timers isolation', () => {
  it('starting sync and grouping polling does not re-trigger load() or kill each other', async () => {
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <EmailsPage />
      </ConfigProvider>,
    );

    const syncBtn = await screen.findByRole('button', { name: /立即同步/ });
    const groupBtn = await screen.findByRole('button', { name: /智能分组/ });
    expect(api.getEmailAccount).toHaveBeenCalledTimes(1);

    vi.useFakeTimers();

    await act(async () => {
      fireEvent.click(syncBtn);
      await Promise.resolve();
    });
    await act(async () => {
      fireEvent.click(groupBtn);
      await Promise.resolve();
    });

    // Neither starting sync nor starting grouping should trigger load() again
    expect(api.getEmailAccount).toHaveBeenCalledTimes(1);

    const syncCallsBefore = api.getEmailSyncStatus.mock.calls.length;
    const groupCallsBefore = api.getEmailGroupingStatus.mock.calls.length;

    await act(async () => {
      vi.advanceTimersByTime(850);
      await Promise.resolve();
    });

    // Both independent timers should still be alive and polling
    expect(api.getEmailSyncStatus.mock.calls.length).toBeGreaterThan(
      syncCallsBefore,
    );
    expect(api.getEmailGroupingStatus.mock.calls.length).toBeGreaterThan(
      groupCallsBefore,
    );
    expect(api.getEmailAccount).toHaveBeenCalledTimes(1);
  });
});
