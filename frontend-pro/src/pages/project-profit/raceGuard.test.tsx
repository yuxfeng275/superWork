import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ProjectProfitReport } from '@/services/superwork/api';
import ProjectProfitPage from './index';

const api = vi.hoisted(() => ({
  getProjectProfitReport: vi.fn(),
  getProjectProfitSyncLogs: vi.fn(),
  getProjectProfitAllocations: vi.fn(),
  getProjectProfitRevenueDetail: vi.fn(),
  getProjectProfitLaborDetail: vi.fn(),
  saveProjectProfitAllocations: vi.fn(),
  syncProjectProfitMonth: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));
vi.mock('@/components/SyncCutoff', () => ({ default: () => null }));
vi.mock('./PendingDeliveryPanel', () => ({ default: () => null }));
vi.mock('@umijs/max', () => ({ history: { push: vi.fn() } }));

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

const makeReport = (year: number, projectName: string): ProjectProfitReport => ({
  year,
  availableMonths: [`${year}-01`],
  lastSyncedAt: `${year}-01-20T10:00:00`,
  lineOptions: [
    {
      businessLineId: 1,
      businessLineName: '云鹿Saas',
      projects: [{ projectId: 100, projectName }],
    },
  ],
  blocks: [
    {
      key: `${year}-01`,
      label: '1月',
      lines: [
        {
          businessLineId: 1,
          businessLineName: '云鹿Saas',
          revenueMode: 'full',
          rows: [
            {
              rowType: 'PROJECT',
              category: '项目',
              projectId: 100,
              projectName,
              editable: true,
              revenue: 100000,
              smsCost: 0,
              directCost: 0,
              platformFee: 0,
              compensation: 0,
              outsourcing: 0,
              softwareGift: 0,
              hours: 1,
              cost: 10000,
              grossProfit: 90000,
              grossProfitRate: 90,
            },
          ],
          total: {
            rowType: 'TOTAL',
            category: null,
            projectId: null,
            projectName: '合计',
            editable: false,
            revenue: 100000,
            smsCost: 0,
            directCost: 0,
            platformFee: 0,
            compensation: 0,
            outsourcing: 0,
            softwareGift: 0,
            hours: 1,
            cost: 10000,
            grossProfit: 90000,
            grossProfitRate: 90,
          },
          residual: {
            rowType: 'RESIDUAL',
            category: '差额',
            projectId: null,
            projectName: '未分配',
            editable: false,
            revenue: 0,
            smsCost: 0,
            directCost: 0,
            platformFee: 0,
            compensation: 0,
            outsourcing: 0,
            softwareGift: 0,
            hours: 0,
            cost: 0,
            grossProfit: 0,
            grossProfitRate: null,
          },
        },
      ],
      summary: null,
    },
  ],
} as unknown as ProjectProfitReport);

beforeEach(() => {
  vi.resetAllMocks();
  api.getProjectProfitSyncLogs.mockResolvedValue([]);
});
afterEach(cleanup);

describe('ProjectProfitPage async race guard', () => {
  it('ignores stale loadReport response when a newer request resolves first', async () => {
    const first = deferred<ProjectProfitReport>();
    const second = deferred<ProjectProfitReport>();
    api.getProjectProfitReport
      .mockReturnValueOnce(first.promise)
      .mockReturnValueOnce(second.promise);

    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <ProjectProfitPage />
      </ConfigProvider>,
    );

    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    expect(api.getProjectProfitReport).toHaveBeenCalledTimes(2);

    await act(async () => {
      second.resolve(makeReport(2026, '最新项目B'));
    });
    expect(await screen.findByText('最新项目B')).toBeInTheDocument();

    await act(async () => {
      first.resolve(makeReport(2025, '过期旧项目A'));
    });
    await waitFor(() => {
      expect(screen.getByText('最新项目B')).toBeInTheDocument();
      expect(screen.queryByText('过期旧项目A')).not.toBeInTheDocument();
    });
  });
});
