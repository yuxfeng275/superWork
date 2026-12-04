import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AiRunDetail, AiRunRow } from '@/services/superwork/api';
import AiRunsPage from './index';

const mocks = vi.hoisted(() => ({
  listAiRuns: vi.fn(),
  getAiRun: vi.fn(),
}));

vi.mock('@/services/superwork/api', () => ({ superworkApi: mocks }));
vi.mock('antd', async (importOriginal) => ({
  ...await importOriginal<typeof import('antd')>(),
  Select: ({ options, value, onChange, 'aria-label': label }: {
    options: { value: string; label: string }[];
    value?: string;
    onChange: (value: string | undefined) => void;
    'aria-label': string;
  }) => (
    <select aria-label={label} value={value ?? ''} onChange={(event) => onChange(event.target.value || undefined)}>
      <option value="">全部</option>
      {options.map((option) => <option key={option.value} value={option.value}>{option.label}</option>)}
    </select>
  ),
}));

const row = (id: number, runNo: string, status = 'SUCCEEDED'): AiRunRow => ({
  id, runNo, kind: 'NIGHT_BATCH', sopCode: 'night-brief', sopVersion: 1,
  projectId: 1, ownerUserId: 7, bizDate: '2026-12-05',
  triggerSource: 'AUTOLOOP', status, epoch: 1, attempt: 1,
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((done, fail) => { resolve = done; reject = fail; });
  return { promise, resolve, reject };
}

function mount() {
  const client = new QueryClient();
  return render(<QueryClientProvider client={client}><AiRunsPage /></QueryClientProvider>);
}

beforeEach(() => {
  vi.resetAllMocks();
  mocks.listAiRuns.mockResolvedValue([row(1, '批次 A'), row(2, '批次 B')]);
});
afterEach(cleanup);

describe('AI 运行的列表与详情', () => {
  it('点击立即打开，旧详情不能覆盖随后打开的批次', async () => {
    const slow = deferred<AiRunDetail>();
    mocks.getAiRun
      .mockReturnValueOnce(slow.promise)
      .mockResolvedValueOnce({ run: { ...row(2, '批次 B'), summary: '批次 B 结论' }, nodes: [] });
    mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(within(drawer).getByRole('status')).toHaveTextContent('正在加载运行详情');
    await waitFor(() => expect(mocks.getAiRun).toHaveBeenCalledWith(1, expect.any(AbortSignal)));
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole('button', { name: '批次 B' }));
    expect(await screen.findByText('批次 B 结论')).toBeVisible();

    await act(async () => slow.resolve({ run: { ...row(1, '批次 A'), summary: '过期 A 结论' }, nodes: [] }));
    expect(screen.getByRole('dialog', { name: '运行详情 批次 B' })).toBeVisible();
    expect(screen.queryByText('过期 A 结论')).not.toBeInTheDocument();
  });

  it('详情关闭后完成的请求不能重新打开抽屉', async () => {
    const slow = deferred<AiRunDetail>();
    mocks.getAiRun.mockReturnValue(slow.promise);
    mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    await waitFor(() => expect(mocks.getAiRun).toHaveBeenCalledTimes(1));
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });

    await act(async () => slow.resolve({ run: row(1, '批次 A'), nodes: [] }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  });

  it('在当前详情内重试，不影响已加载的列表', async () => {
    mocks.getAiRun.mockRejectedValueOnce(new Error('合成错误')).mockResolvedValueOnce({
      run: { ...row(1, '批次 A'), summary: '重新取得的结论' }, nodes: [],
    });
    mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('运行详情加载失败')).toBeVisible();
    fireEvent.click(within(drawer).getByRole('button', { name: '重试' }));

    expect(await within(drawer).findByText('重新取得的结论')).toBeVisible();
    expect(mocks.listAiRuns).toHaveBeenCalledTimes(1);
  });

  it('保留当前筛选的缓存记录，旧筛选响应不会覆盖新结果', async () => {
    const refresh = deferred<AiRunRow[]>();
    mocks.listAiRuns
      .mockResolvedValueOnce([row(1, '批次 A')])
      .mockReturnValueOnce(refresh.promise)
      .mockResolvedValueOnce([row(3, '筛选后的批次', 'FAILED')]);
    mount();
    await screen.findByRole('button', { name: '批次 A' });
    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    expect(screen.getByRole('button', { name: '批次 A' })).toBeVisible();
    await waitFor(() => expect(mocks.listAiRuns).toHaveBeenCalledTimes(2));

    fireEvent.change(screen.getByLabelText('按状态筛选'), { target: { value: 'FAILED' } });
    expect(await screen.findByRole('button', { name: '筛选后的批次' })).toBeVisible();
    await act(async () => refresh.resolve([row(2, '过期列表')]));
    expect(screen.getByRole('button', { name: '筛选后的批次' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '过期列表' })).not.toBeInTheDocument();
  });
});
