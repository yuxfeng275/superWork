import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { BizLineProfitReport } from '@/services/superwork/api';
import BlProfitPage from './index';

const api = vi.hoisted(() => ({
  getBlProfitReport: vi.fn(),
  getBlProfitSyncLogs: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));
vi.mock('@/components/SyncCutoff', () => ({ default: () => null }));
vi.mock('@umijs/max', () => ({ history: { push: vi.fn() } }));

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

const makeReport = (year: number, lineName: string): BizLineProfitReport => ({
  year,
  lines: [
    {
      businessLineName: lineName,
      months: [
        {
          yearMonth: `${year}-01`,
          revenue: 100000,
          smsCost: 0,
          directCost: 0,
          platformFee: 0,
          compensation: 0,
          outsourcing: 0,
          softwareGift: 0,
          totalHours: 1,
          hoursRatio: 10,
          expense1: 0,
          laborCost1: 10000,
          grossProfit: 90000,
          grossProfitRate: 90,
          netProfit: 90000,
          netProfitRate: 90,
        },
      ],
    },
  ],
} as unknown as BizLineProfitReport);

beforeEach(() => {
  vi.resetAllMocks();
  api.getBlProfitSyncLogs.mockResolvedValue([]);
});
afterEach(cleanup);

describe('BlProfitPage async race guard', () => {
  it('ignores stale response from earlier request when a newer request finishes first', async () => {
    const first = deferred<BizLineProfitReport>();
    const second = deferred<BizLineProfitReport>();
    api.getBlProfitReport
      .mockReturnValueOnce(first.promise)
      .mockReturnValueOnce(second.promise);

    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <BlProfitPage />
      </ConfigProvider>,
    );

    // Trigger a second load before the first resolves
    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    expect(api.getBlProfitReport).toHaveBeenCalledTimes(2);

    // Second (newer) response arrives first
    await act(async () => {
      second.resolve(makeReport(2026, '最新业务线'));
    });
    expect((await screen.findAllByText('最新业务线')).length).toBeGreaterThan(0);

    // First (stale) response arrives later and must NOT overwrite newer data
    await act(async () => {
      first.resolve(makeReport(2025, '过期旧业务线'));
    });
    await waitFor(() => {
      expect(screen.getAllByText('最新业务线').length).toBeGreaterThan(0);
      expect(screen.queryByText('过期旧业务线')).not.toBeInTheDocument();
    });
  });
});
