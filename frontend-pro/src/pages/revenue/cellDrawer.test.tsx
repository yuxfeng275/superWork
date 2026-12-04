import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import RevenuePage from './index';

const api = vi.hoisted(() => ({
  getRevenueMatrix: vi.fn(), getRevenuePending: vi.fn(), getRevenueEstimates: vi.fn(),
  getRevenueImportBatches: vi.fn(), getDeliveryContractBatches: vi.fn(), getPendingDeliveryContracts: vi.fn(),
  getMappedDeliveryContracts: vi.fn(), getBusinessLines: vi.fn(), getProjects: vi.fn(),
  getRevenueSalesProjects: vi.fn(), getRevenueOpportunityOptions: vi.fn(),
  getRevenueCellDetail: vi.fn(), createRevenueEstimate: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));
vi.mock('@umijs/max', () => ({ useLocation: () => ({ pathname: '/revenue/worktime' }) }));
vi.mock('@/components/SyncCutoff', () => ({ default: () => null }));

const month = '2026-01';
const cell = { hours: 1, cost: 1000, source: 'actual' };
const row = (suffix: string) => ({
  kind: 'project', name: `合成营收项目 ${suffix}`, rowKey: `project:${suffix}`, months: [cell], totals: cell,
});
const worklog = (name: string) => ({
  id: 1, yearMonth: month, businessLineName: '合成线', businessLineId: 7,
  projectNameRaw: name, employeeName: name, workType: 'project', hours: 1, pending: 0,
});

beforeEach(() => {
  vi.resetAllMocks();
  api.getRevenueMatrix.mockResolvedValue({
    year: 2026, months: [{ yearMonth: month, closed: true }],
    lines: [{ businessLineId: 7, businessLineName: '合成线', mode: 'full',
      sections: [{ type: 'project', rows: [row('A'), row('B')] }], monthTotals: [cell], totals: cell }],
    monthTotals: [cell], grandTotal: cell,
    overview: { totalHours: 2, projectHours: 2, salesHours: 0, totalCost: 2000, closedMonthCount: 1 },
  });
  api.getRevenuePending.mockResolvedValue({ worklog: [], cost: [] });
  for (const fn of [api.getRevenueEstimates, api.getRevenueImportBatches, api.getDeliveryContractBatches,
    api.getPendingDeliveryContracts, api.getMappedDeliveryContracts, api.getRevenueSalesProjects,
    api.getRevenueOpportunityOptions]) fn.mockResolvedValue([]);
  api.getBusinessLines.mockResolvedValue({ records: [] });
  api.getProjects.mockResolvedValue({ records: [] });
});
afterEach(cleanup);

async function open(suffix: 'A' | 'B') {
  const label = await screen.findByText(`合成营收项目 ${suffix}`);
  fireEvent.click(label.closest('tr')!.querySelector('td.clickable')!);
  return screen.findByRole('dialog', { name: new RegExp(`/ 合成营收项目 ${suffix} /`) });
}

function close(dialog: HTMLElement) {
  fireEvent.keyDown(dialog, { key: 'Escape', keyCode: 27 });
}

describe('营收单元格明细按业务线、行和月份隔离', () => {
  it('A 延迟返回不覆盖 B 的实际明细，也不会关闭或重开抽屉', async () => {
    let finish!: (result: unknown) => void;
    api.getRevenueCellDetail.mockReturnValueOnce(new Promise((resolve) => { finish = resolve; }))
      .mockResolvedValueOnce({ closed: true, worklogEntries: [worklog('B 专属记录')] });
    render(<ConfigProvider theme={{ token: { motion: false } }}><RevenuePage /></ConfigProvider>);
    close(await open('A'));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    const b = await open('B');
    expect(await within(b).findByText('B 专属记录')).toBeVisible();

    await act(async () => finish({ closed: false, estimates: [{ id: 2, description: 'A 迟到估算' }] }));
    expect(within(b).getByText('B 专属记录')).toBeVisible();
    expect(within(b).queryByText('A 迟到估算')).not.toBeInTheDocument();
    close(b);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  });

  it('B 读取失败时仍显示 B，但无编辑入口，重试正确的元组', async () => {
    api.getRevenueCellDetail.mockResolvedValueOnce({ closed: true, worklogEntries: [worklog('A 专属记录')] })
      .mockRejectedValueOnce(new Error('synthetic unavailable'))
      .mockResolvedValueOnce({ closed: true, worklogEntries: [worklog('B 恢复记录')] });
    render(<ConfigProvider theme={{ token: { motion: false } }}><RevenuePage /></ConfigProvider>);
    const a = await open('A');
    expect(await within(a).findByText('A 专属记录')).toBeVisible();
    close(a);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    const b = await open('B');
    expect(await within(b).findByText('这个单元格的明细暂时无法查看')).toBeVisible();
    expect(within(b).queryByText('A 专属记录')).not.toBeInTheDocument();
    expect(within(b).queryByRole('button', { name: '新增预估' })).not.toBeInTheDocument();
    expect(within(b).queryByRole('button', { name: '新增工时' })).not.toBeInTheDocument();
    fireEvent.click(within(b).getByRole('button', { name: '重试读取单元格' }));
    expect(await within(b).findByText('B 恢复记录')).toBeVisible();
    expect(api.getRevenueCellDetail.mock.calls).toEqual([
      [month, 7, 'project:A'], [month, 7, 'project:B'], [month, 7, 'project:B'],
    ]);
    expect(api.createRevenueEstimate).not.toHaveBeenCalled();
  });
});
