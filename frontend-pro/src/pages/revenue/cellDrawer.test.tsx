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

const year = new Date().getFullYear();
const month = `${year}-01`;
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
  vi.stubEnv('NODE_ENV', 'development');
  api.getRevenueMatrix.mockImplementation(async (requestedYear: number) => ({
    year: requestedYear, months: [{ yearMonth: `${requestedYear}-01`, closed: true }],
    lines: [{ businessLineId: 7, businessLineName: '合成线', mode: 'full',
      sections: [{ type: 'project', rows: requestedYear === year ? [row('A'), row('B')] : [row('新年度')] }], monthTotals: [cell], totals: cell }],
    monthTotals: [cell], grandTotal: cell,
    overview: { totalHours: 2, projectHours: 2, salesHours: 0, totalCost: 2000, closedMonthCount: 1 },
  }));
  api.getRevenuePending.mockResolvedValue({ worklog: [], cost: [] });
  for (const fn of [api.getRevenueEstimates, api.getRevenueImportBatches, api.getDeliveryContractBatches,
    api.getPendingDeliveryContracts, api.getMappedDeliveryContracts, api.getRevenueSalesProjects,
    api.getRevenueOpportunityOptions]) fn.mockResolvedValue([]);
  api.getBusinessLines.mockResolvedValue({ records: [] });
  api.getProjects.mockResolvedValue({ records: [] });
});
afterEach(() => {
  cleanup();
  vi.unstubAllEnvs();
});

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

  async function startEstimate(drawer: HTMLElement, text: string) {
    fireEvent.click(await within(drawer).findByRole('button', { name: '新增预估' }));
    const modal = await screen.findByRole('dialog', { name: '新增营收预估' });
    fireEvent.change(within(modal).getByPlaceholderText('例如：皇家标品升级'), { target: { value: text } });
    return modal;
  }

  it('旧年度的保存回执不会请求旧矩阵或覆盖新年度', async () => {
    let finish!: () => void;
    api.createRevenueEstimate.mockReturnValueOnce(new Promise<void>((resolve) => { finish = resolve; }));
    api.getRevenueCellDetail.mockResolvedValue({ closed: false, estimates: [] });
    render(<ConfigProvider theme={{ token: { motion: false } }}><RevenuePage /></ConfigProvider>);
    const drawer = await open('A');
    const estimate = await startEstimate(drawer, '旧年预估');
    fireEvent.click(within(estimate).getByRole('button', { name: '保存预估' }));
    await waitFor(() => expect(api.createRevenueEstimate).toHaveBeenCalledTimes(1));
    fireEvent.click(within(estimate).getByRole('button', { name: /取\s*消/ }));
    close(drawer);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    fireEvent.mouseDown(screen.getByRole('combobox', { name: '选择年份' }));
    fireEvent.click(await screen.findByText(`${year + 1} 年`, { selector: '.ant-select-item-option-content' }));
    expect(await screen.findByText('合成营收项目 新年度')).toBeVisible();

    await act(async () => finish());

    expect(api.getRevenueMatrix.mock.calls).toEqual([[year], [year + 1]]);
    expect(screen.getByText('合成营收项目 新年度')).toBeVisible();
    expect(screen.queryByText('合成营收项目 A')).not.toBeInTheDocument();
  });

  it('同一格重开第二个表单后，第一笔回执不关闭第二个或清除文字', async () => {
    let finish!: () => void;
    api.createRevenueEstimate.mockReturnValueOnce(new Promise<void>((resolve) => { finish = resolve; }));
    api.getRevenueCellDetail.mockResolvedValue({ closed: false, estimates: [] });
    render(<ConfigProvider theme={{ token: { motion: false } }}><RevenuePage /></ConfigProvider>);
    const drawer = await open('A');
    const first = await startEstimate(drawer, '首次提交');
    fireEvent.click(within(first).getByRole('button', { name: '保存预估' }));
    await waitFor(() => expect(api.createRevenueEstimate).toHaveBeenCalledTimes(1));
    fireEvent.click(within(first).getByRole('button', { name: /取\s*消/ }));
    await waitFor(() => expect(screen.queryByRole('dialog', { name: '新增营收预估' })).not.toBeInTheDocument());
    const second = await startEstimate(drawer, '第二个未提交表单');

    await act(async () => finish());

    await waitFor(() => expect(api.getRevenueCellDetail.mock.calls).toEqual([
      [month, 7, 'project:A'], [month, 7, 'project:A'],
    ]));
    expect(second).toBeVisible();
    expect(within(second).getByPlaceholderText('例如：皇家标品升级')).toHaveValue('第二个未提交表单');
    expect(api.createRevenueEstimate).toHaveBeenCalledTimes(1);
  });


  it('整个抽屉重开同一格后，旧回执刷新已保存明细但不碰新的表单草稿', async () => {
    let finish!: () => void;
    api.createRevenueEstimate.mockReturnValueOnce(new Promise<void>((resolve) => { finish = resolve; }));
    const blank = { closed: false, estimates: [] };
    api.getRevenueCellDetail.mockResolvedValueOnce(blank).mockResolvedValueOnce(blank)
      .mockResolvedValueOnce({ closed: false, estimates: [{
        id: 3, description: '旧表单已落库', personMonths: 1, workType: 'project',
      }] });
    render(<ConfigProvider theme={{ token: { motion: false } }}><RevenuePage /></ConfigProvider>);
    const oldDrawer = await open('A');
    const first = await startEstimate(oldDrawer, '旧表单已落库');
    fireEvent.click(within(first).getByRole('button', { name: '保存预估' }));
    await waitFor(() => expect(api.createRevenueEstimate).toHaveBeenCalledTimes(1));
    fireEvent.click(within(first).getByRole('button', { name: '取消' }));
    close(oldDrawer);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    const reopened = await open('A');
    const second = await startEstimate(reopened, '重开后的新草稿');
    await act(async () => finish());
    await waitFor(() => expect(api.getRevenueCellDetail.mock.calls).toEqual([
      [month, 7, 'project:A'], [month, 7, 'project:A'], [month, 7, 'project:A'],
    ]));
    expect(second).toBeVisible();
    expect(within(second).getByPlaceholderText('例如：皇家标品升级')).toHaveValue('重开后的新草稿');
    fireEvent.click(within(second).getByRole('button', { name: '取消' }));
    expect(await within(reopened).findByText('旧表单已落库')).toBeVisible();
    expect(api.createRevenueEstimate).toHaveBeenCalledTimes(1);
  });

});
