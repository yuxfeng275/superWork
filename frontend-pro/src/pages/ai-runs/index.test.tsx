import { onlineManager, QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { message } from 'antd';
import {
  type AiRunDetail,
  type AiRunDiagnostics,
  type AiRunMetrics,
  type AiRunRow,
  ApiRequestError,
} from '@/services/superwork/api';
import AiRunsPage from './index';

const mocks = vi.hoisted(() => ({
  listAiRuns: vi.fn(),
  getAiRunMetrics: vi.fn(),
  getAiRunDiagnostics: vi.fn(),
  getAiRun: vi.fn(),
  decideRunGate: vi.fn(),
  cancelAiRun: vi.fn(),
  reconcileAiRun: vi.fn(),
  listProjects: vi.fn(),
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: mocks,
}));
vi.mock('@/services/superwork/projectSpaceApi', () => ({
  projectSpaceApi: {
    listProjects: mocks.listProjects,
  },
}));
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
  DatePicker: ({ value, onChange, 'aria-label': label, placeholder }: {
    value?: { format: (fmt: string) => string } | null;
    onChange?: (date: unknown, dateString: string) => void;
    'aria-label'?: string;
    placeholder?: string;
  }) => (
    <input
      aria-label={label}
      placeholder={placeholder}
      value={value ? value.format('YYYY-MM-DD') : ''}
      onChange={(event) => onChange?.(null, event.target.value)}
    />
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
  return { client, ...render(<QueryClientProvider client={client}><AiRunsPage /></QueryClientProvider>) };
}

const defaultMetrics: AiRunMetrics = {
  days: 7,
  totalRuns: 10,
  succeededRuns: 8,
  partialRuns: 0,
  failedRuns: 1,
  cancelledRuns: 0,
  runningRuns: 1,
  waitingHumanRuns: 0,
  unknownRuns: 0,
  completionRate: 0.89,
  avgDurationMs: 12000,
  totalInvocations: 20,
  unknownInvocations: 0,
};

beforeEach(() => {
  vi.resetAllMocks();
  mocks.listProjects.mockResolvedValue([
    { id: 1, name: '合拍主仓' },
    { id: 2, name: '效率平台' },
  ]);
  mocks.listAiRuns.mockResolvedValue([row(1, '批次 A'), row(2, '批次 B')]);
  mocks.getAiRunMetrics.mockResolvedValue(defaultMetrics);
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  cleanup();
});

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
    const signal: AbortSignal = mocks.getAiRun.mock.calls[0][1];
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(signal.aborted).toBe(true));

    await act(async () => slow.resolve({ run: row(1, '批次 A'), nodes: [] }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  });

  it('按 Esc 关闭详情后无滚动地把键盘焦点还给打开它的批次', async () => {
    mocks.getAiRun.mockResolvedValue({ run: row(1, '批次 A'), nodes: [] });
    mount();
    const trigger = await screen.findByRole('button', { name: '批次 A' });
    const focus = vi.spyOn(trigger, 'focus');
    fireEvent.click(trigger);
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('还没有运行步骤')).toBeVisible();

    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });

    await waitFor(() => expect(trigger).toHaveFocus());
    expect(focus).toHaveBeenCalledWith({ preventScroll: true });
  });

  it('不可查看的批次从列表剔除后，关闭详情还焦点到列表刷新控件', async () => {
    mocks.getAiRun.mockRejectedValue(new ApiRequestError('synthetic unavailable', 200, 404));
    mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('这条运行记录已不可查看')).toBeVisible();
    expect(screen.queryByRole('button', { name: '批次 A' })).not.toBeInTheDocument();

    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });

    await waitFor(() => expect(screen.getByRole('button', { name: '刷新' })).toHaveFocus());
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

  it.each([
    [200, 401], [200, 403], [200, 404], [401, undefined], [403, undefined], [404, undefined],
  ])('重新查看时 HTTP %s、业务码 %s 已拒绝，移除旧结论及节点缓存', async (status, code) => {
    const result = {
      run: { ...row(1, '批次 A'), summary: '只对当前授权可见的结论' },
      nodes: [{ id: 21, runId: 1, nodeKey: 'draft', seq: 2, executorKind: 'sidecar',
        status: 'SUCCEEDED', attempt: 1, maxAttempt: 2, reworkCount: 0 }],
    };
    const denied = deferred<AiRunDetail>();
    mocks.getAiRun.mockResolvedValueOnce(result).mockReturnValueOnce(denied.promise);
    const { client } = mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    let drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('只对当前授权可见的结论')).toBeVisible();
    expect(await within(drawer).findByText('整理待评审方案')).toBeVisible();
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: '批次 A' }));
    drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    await waitFor(() => expect(mocks.getAiRun).toHaveBeenCalledTimes(2));
    expect(within(drawer).queryByText('只对当前授权可见的结论')).not.toBeInTheDocument();
    await act(async () => denied.reject(new ApiRequestError('synthetic denied', status, code)));
    expect(await within(drawer).findByText('这条运行记录已不可查看')).toBeVisible();
    expect(within(drawer).queryByText('整理待评审方案')).not.toBeInTheDocument();
    expect(within(drawer).queryByRole('button', { name: '重试' })).not.toBeInTheDocument();
    expect(client.getQueryData(['ai-run-detail', 1])).toEqual({ unavailable: true });
  });

  it('详情重验网络失败时保留已获结论，并可在同一抽屉重试', async () => {
    const cached = { ...row(1, '批次 A'), summary: '已获的结论' };
    mocks.getAiRun
      .mockResolvedValueOnce({ run: cached, nodes: [] })
      .mockRejectedValueOnce(new ApiRequestError('synthetic offline', 0))
      .mockResolvedValueOnce({ run: { ...cached, summary: '最新结论' }, nodes: [] });
    const { client } = mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('已获的结论')).toBeVisible();

    await act(async () => client.invalidateQueries({ queryKey: ['ai-run-detail', 1] }));
    expect(await within(drawer).findByText('刷新详情失败，仍显示上次加载的内容')).toBeVisible();
    expect(within(drawer).getByText('已获的结论')).toBeVisible();
    fireEvent.click(within(drawer).getByRole('button', { name: '重试' }));
    expect(await within(drawer).findByText('最新结论')).toBeVisible();
  });

  it.each([0, 403])('列表再次读取 HTTP %s 时按失败类型保留或清除已有证据', async (status) => {
    mocks.listAiRuns.mockResolvedValueOnce([row(1, '批次 A')])
      .mockRejectedValueOnce(new ApiRequestError('synthetic unavailable', status));
    mocks.getAiRun.mockResolvedValueOnce({
      run: { ...row(1, '批次 A'), summary: '原详情内容' }, nodes: [],
    });
    const { client } = mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('原详情内容')).toBeVisible();

    await act(async () => client.invalidateQueries({ queryKey: ['ai-runs'] }));
    if (status === 403) {
      expect(await within(drawer).findByText('这条运行记录已不可查看')).toBeVisible();
      expect(within(drawer).queryByText('原详情内容')).not.toBeInTheDocument();
      await waitFor(() => expect(client.getQueryData(['ai-run-detail', 1])).toBeUndefined());
      expect(screen.queryByRole('button', { name: '批次 A' })).not.toBeInTheDocument();
      expect(await screen.findByText('运行记录已不可查看')).toBeVisible();
    } else {
      expect(await screen.findByText('刷新失败，仍显示上次加载的记录')).toBeVisible();
      expect(within(drawer).getByText('原详情内容')).toBeVisible();
      expect(client.getQueryData(['ai-runs', undefined, undefined, undefined, undefined])).toEqual({
        value: [row(1, '批次 A')],
      });
    }
  });


  it('详情被拒时从所有列表剔除该条，正在刷新的旧响应无法恢复它', async () => {
    const denied = { ...row(1, '不可查看的批次'), summary: '列表也保存了旧结论' };
    const visible = row(2, '可查看的批次');
    const oldRefresh = deferred<AiRunRow[]>();
    mocks.listAiRuns
      .mockResolvedValueOnce([denied, visible])
      .mockResolvedValueOnce([denied, visible])
      .mockReturnValueOnce(oldRefresh.promise);
    mocks.getAiRun.mockRejectedValue(new ApiRequestError('synthetic denied', 200, 404));
    const { client } = mount();

    await screen.findByText('列表也保存了旧结论');
    fireEvent.change(screen.getByLabelText('按状态筛选'), { target: { value: 'SUCCEEDED' } });
    await waitFor(() =>
      expect(
        client.getQueryData(['ai-runs', 'SUCCEEDED', undefined, undefined, undefined]),
      ).toEqual({
        value: [denied, visible],
      }),
    );
    fireEvent.change(screen.getByLabelText('按状态筛选'), { target: { value: '' } });
    await waitFor(() => expect(mocks.listAiRuns).toHaveBeenCalledTimes(3));
    const signal: AbortSignal = mocks.listAiRuns.mock.calls[2][1];
    fireEvent.click(screen.getByRole('button', { name: '不可查看的批次' }));

    const drawer = await screen.findByRole('dialog', { name: '运行详情 不可查看的批次' });
    expect(await within(drawer).findByText('这条运行记录已不可查看')).toBeVisible();
    expect(signal.aborted).toBe(true);
    await act(async () => oldRefresh.resolve([denied, visible]));
    expect(client.getQueryData(['ai-runs', undefined, undefined, undefined, undefined])).toEqual({
      value: [visible],
    });
    expect(
      client.getQueryData(['ai-runs', 'SUCCEEDED', undefined, undefined, undefined]),
    ).toEqual({ value: [visible] });
    expect(screen.queryByText('列表也保存了旧结论')).not.toBeInTheDocument();
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(screen.queryByRole('button', { name: '不可查看的批次' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '可查看的批次' })).toBeVisible();
  });

  it('离线重开时不展示未经本次核验的旧详情，联网后继续核验', async () => {
    mocks.getAiRun
      .mockResolvedValueOnce({ run: { ...row(1, '批次 A'), summary: '离线前的结论' }, nodes: [] })
      .mockRejectedValueOnce(new ApiRequestError('synthetic denied', 200, 404));
    mount();
    fireEvent.click(await screen.findByRole('button', { name: '批次 A' }));
    let drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
    expect(await within(drawer).findByText('离线前的结论')).toBeVisible();
    fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await act(async () => onlineManager.setOnline(false));
    try {
      fireEvent.click(screen.getByRole('button', { name: '批次 A' }));
      drawer = await screen.findByRole('dialog', { name: '运行详情 批次 A' });
      expect(await within(drawer).findByText('等待联网核验运行详情')).toBeVisible();
      expect(within(drawer).queryByText('离线前的结论')).not.toBeInTheDocument();
      expect(mocks.getAiRun).toHaveBeenCalledTimes(1);

      await act(async () => onlineManager.setOnline(true));
      expect(await within(drawer).findByText('这条运行记录已不可查看')).toBeVisible();
      expect(within(drawer).queryByText('离线前的结论')).not.toBeInTheDocument();
    } finally {
      onlineManager.setOnline(true);
    }
  });

  it('展示 Pi 沙箱编码节点、执行器标签（含历史 LoopForge）、审批闸门操作与 Draft PR/MR 制品链接', async () => {
    const codeRun: AiRunRow = {
      ...row(9, 'CT-20261230-001', 'WAITING_HUMAN'),
      kind: 'CODE_TASK',
      sopCode: 'code-delivery',
      summary: '技术方案已生成，等待人工拍板',
    };
    mocks.listAiRuns.mockResolvedValue([codeRun]);
    mocks.getAiRun.mockResolvedValue({
      run: codeRun,
      nodes: [
        {
          id: 91,
          runId: 9,
          nodeKey: 'context_pack',
          seq: 1,
          executorKind: 'none',
          status: 'SUCCEEDED',
          attempt: 1,
          maxAttempt: 2,
          reworkCount: 0,
        },
        {
          id: 92,
          runId: 9,
          nodeKey: 'plan_gate',
          seq: 3,
          executorKind: 'none',
          status: 'WAITING_GATE',
          attempt: 1,
          maxAttempt: 2,
          reworkCount: 0,
        },
        {
          id: 93,
          runId: 9,
          nodeKey: 'code_exec',
          seq: 4,
          executorKind: 'pi-runner',
          status: 'RUNNING',
          attempt: 1,
          maxAttempt: 2,
          reworkCount: 0,
        },
        {
          id: 94,
          runId: 9,
          nodeKey: 'code_exec',
          seq: 5,
          executorKind: 'loopforge',
          status: 'SUCCEEDED',
          attempt: 1,
          maxAttempt: 2,
          reworkCount: 0,
        },
      ],
      gates: [
        {
          id: 501,
          runId: 9,
          nodeId: 92,
          status: 'PENDING',
          requestedAttempt: 1,
          requestedRework: 0,
          question: '请审批技术方案「支持导出 CSV」',
        },
      ],
      artifacts: [
        {
          id: 701,
          kind: 'PATCH',
          title: '[代码] 支持导出 CSV',
          branch: 'ai/CT-20261230-001',
          commitSha: 'abc1234567890',
          mrUrl: 'https://git.example.com/pr/42',
          testSummary: '15 tests passed',
        },
      ],
    });
    mocks.decideRunGate.mockResolvedValue({ id: 501, runId: 9, nodeId: 92, status: 'APPROVED' });

    mount();
    const runBtn = await screen.findByRole('button', { name: 'CT-20261230-001' });
    expect(screen.getAllByText('Pi 沙箱编码').length).toBeGreaterThan(0);
    fireEvent.click(runBtn);
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-20261230-001' });

    expect(await within(drawer).findByText('上下文打包')).toBeVisible();
    expect(within(drawer).getByText('方案拍板')).toBeVisible();
    expect(within(drawer).getAllByText('Pi 沙箱编码提 PR').length).toBe(2);
    expect(within(drawer).getByText('Pi 沙箱')).toBeVisible();
    expect(within(drawer).getByText('历史沙箱 (LoopForge)')).toBeVisible();
    expect(within(drawer).getByText('请审批技术方案「支持导出 CSV」')).toBeVisible();
    expect(within(drawer).getByRole('link', { name: '查看 Draft PR / MR' })).toHaveAttribute(
      'href',
      'https://git.example.com/pr/42',
    );
    expect(within(drawer).getByText(/15 tests passed/)).toBeVisible();

    fireEvent.click(within(drawer).getByRole('button', { name: /通\s*过/ }));
    await waitFor(() =>
      expect(mocks.decideRunGate).toHaveBeenCalledWith(9, 501, {
        approve: true,
        reason: undefined,
        expectedAttempt: 1,
        expectedRework: 0,
      }),
    );
  });

  it('拦截非 http/https 的 mrUrl（如 javascript: XSS），不渲染超链接', async () => {
    const xssRun: AiRunRow = {
      ...row(10, 'CT-20261230-XSS', 'SUCCEEDED'),
      kind: 'CODE_TASK',
      sopCode: 'code-delivery',
    };
    mocks.listAiRuns.mockResolvedValue([xssRun]);
    mocks.getAiRun.mockResolvedValue({
      run: xssRun,
      nodes: [],
      gates: [],
      artifacts: [
        {
          id: 702,
          kind: 'PATCH',
          title: '[代码] XSS 防护测试',
          branch: 'ai/CT-20261230-XSS',
          mrUrl: 'javascript:alert(1)',
        },
      ],
    });

    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'CT-20261230-XSS' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-20261230-XSS' });
    expect(await within(drawer).findByText('[代码] XSS 防护测试')).toBeVisible();
    expect(within(drawer).queryByRole('link', { name: '查看 Draft PR / MR' })).not.toBeInTheDocument();
  });

  it('筛选区透传 status/kind/projectId/bizDate，且项目列表加载失败不影响主列表', async () => {
    mocks.listProjects.mockRejectedValueOnce(new ApiRequestError('无权读取项目列表', 403));
    mount();
    await screen.findByRole('button', { name: '批次 A' });

    fireEvent.change(screen.getByLabelText('按状态筛选'), { target: { value: 'RUNNING' } });
    fireEvent.change(screen.getByLabelText('按类型筛选'), { target: { value: 'CODE_TASK' } });
    fireEvent.change(screen.getByLabelText('按业务日筛选'), { target: { value: '2026-12-30' } });

    await waitFor(() =>
      expect(mocks.listAiRuns).toHaveBeenLastCalledWith(
        { status: 'RUNNING', kind: 'CODE_TASK', projectId: undefined, bizDate: '2026-12-30' },
        expect.any(AbortSignal),
      ),
    );
    cleanup();

    mocks.listProjects.mockResolvedValue([{ id: 12, name: '核心平台' }]);
    mount();
    await screen.findByRole('option', { name: '核心平台' });
    fireEvent.change(screen.getByLabelText('按项目筛选'), { target: { value: '12' } });
    await waitFor(() =>
      expect(mocks.listAiRuns).toHaveBeenLastCalledWith(
        { status: undefined, kind: undefined, projectId: 12, bizDate: undefined },
        expect.any(AbortSignal),
      ),
    );
  });

  it('详情抽屉安全纯文本渲染节点 errorMessage（不执行 HTML）', async () => {
    const failedRun = row(11, 'CT-ERR', 'FAILED');
    const rawError = '<img src=x onerror=alert(1)> 远端仓库返回 502';
    mocks.listAiRuns.mockResolvedValue([failedRun]);
    mocks.getAiRun.mockResolvedValue({
      run: failedRun,
      nodes: [
        {
          id: 111,
          runId: 11,
          nodeKey: 'code_exec',
          seq: 1,
          executorKind: 'sidecar',
          status: 'FAILED',
          attempt: 1,
          maxAttempt: 2,
          reworkCount: 0,
          errorMessage: rawError,
        },
      ],
    });
    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'CT-ERR' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-ERR' });
    expect(await within(drawer).findByText(rawError)).toBeVisible();
    expect(drawer.querySelector('img')).toBeNull();
  });

  it('取消运行需二次确认，成功后刷新列表与详情；报错展示后端中文提示', async () => {
    const errorSpy = vi.spyOn(message, 'error');
    const runningRun: AiRunRow = {
      ...row(20, 'CT-CANCEL', 'RUNNING'),
      kind: 'CODE_TASK',
      sopCode: 'code-delivery',
    };
    const cancelledRun: AiRunRow = { ...runningRun, status: 'CANCELLED', summary: '已人工取消' };
    mocks.listAiRuns.mockResolvedValueOnce([runningRun]).mockResolvedValue([cancelledRun]);
    mocks.getAiRun
      .mockResolvedValueOnce({ run: runningRun, nodes: [] })
      .mockResolvedValue({ run: cancelledRun, nodes: [] });
    mocks.cancelAiRun
      .mockRejectedValueOnce(new ApiRequestError('运行状态已变更，无法取消', 409))
      .mockResolvedValueOnce({ run: cancelledRun, nodes: [] });

    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'CT-CANCEL' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-CANCEL' });

    fireEvent.click(await within(drawer).findByRole('button', { name: '取消运行' }));
    expect(mocks.cancelAiRun).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', { name: '确认取消' }));
    await waitFor(() => expect(mocks.cancelAiRun).toHaveBeenCalledWith(20));
    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('运行状态已变更，无法取消'));

    const retryCancelBtn = within(drawer).getByRole('button', { name: /取消运行/ });
    await waitFor(() =>
      expect(retryCancelBtn.classList.contains('ant-btn-loading')).toBe(false),
    );
    fireEvent.click(retryCancelBtn);
    fireEvent.click(await screen.findByRole('button', { name: '确认取消' }));
    await waitFor(() => expect(mocks.cancelAiRun).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(mocks.listAiRuns.mock.calls.length).toBeGreaterThanOrEqual(2));
    await waitFor(() => expect(within(drawer).queryByRole('button', { name: /取消运行/ })).toBeNull());
  });

  it('核对远端状态仅在符合条件的 CODE_TASK 展示并调用 reconcileAiRun', async () => {
    const unknownRun: AiRunRow = {
      ...row(21, 'CT-RECON', 'PARTIAL'),
      kind: 'CODE_TASK',
      sopCode: 'code-delivery',
      summary: '等待核对',
    };
    const reconciledRun: AiRunRow = {
      ...unknownRun,
      status: 'SUCCEEDED',
      summary: 'PR 已创建并核实',
    };
    mocks.listAiRuns.mockResolvedValue([unknownRun]);
    mocks.getAiRun
      .mockResolvedValueOnce({ run: unknownRun, nodes: [], unknownInvocations: 1 })
      .mockResolvedValue({ run: reconciledRun, nodes: [], unknownInvocations: 0 });
    mocks.reconcileAiRun.mockResolvedValueOnce({
      run: reconciledRun,
      nodes: [],
      unknownInvocations: 0,
    });

    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'CT-RECON' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-RECON' });
    const btn = await within(drawer).findByRole('button', { name: '核对远端状态' });
    fireEvent.click(btn);
    await waitFor(() => expect(mocks.reconcileAiRun).toHaveBeenCalledWith(21));
    await waitFor(() => expect(within(drawer).getByText('PR 已创建并核实')).toBeVisible());
    await waitFor(() => expect(within(drawer).queryByRole('button', { name: '核对远端状态' })).toBeNull());
  });

  it('仅在存在 RUNNING 运行且页面可见时每 10s 自动轮询，并在卸载后停止', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const originalVisibility = Object.getOwnPropertyDescriptor(document, 'visibilityState');
    let visibility: DocumentVisibilityState = 'visible';
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => visibility,
    });
    try {
      const running = row(30, 'CT-POLL', 'RUNNING');
      const finished = row(30, 'CT-POLL', 'SUCCEEDED');
      mocks.listAiRuns
        .mockResolvedValueOnce([running])
        .mockResolvedValueOnce([running])
        .mockResolvedValueOnce([finished]);
      mocks.getAiRun
        .mockResolvedValueOnce({ run: running, nodes: [] })
        .mockResolvedValueOnce({ run: running, nodes: [] })
        .mockResolvedValueOnce({ run: finished, nodes: [] });

      const { unmount } = mount();
      fireEvent.click(await screen.findByRole('button', { name: 'CT-POLL' }));
      await screen.findByRole('dialog', { name: '运行详情 CT-POLL' });
      await waitFor(() => {
        expect(mocks.listAiRuns).toHaveBeenCalledTimes(1);
        expect(mocks.getAiRun).toHaveBeenCalledTimes(1);
      });

      // 页面隐藏时不轮询
      visibility = 'hidden';
      await act(async () => {
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(11_000);
      });
      expect(mocks.listAiRuns).toHaveBeenCalledTimes(1);
      expect(mocks.getAiRun).toHaveBeenCalledTimes(1);

      // 恢复可见后每 10s 轮询列表与详情
      visibility = 'visible';
      await act(async () => {
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(10_000);
      });
      await waitFor(() => {
        expect(mocks.listAiRuns).toHaveBeenCalledTimes(2);
        expect(mocks.getAiRun).toHaveBeenCalledTimes(2);
      });

      // 变为终态后停止轮询
      await act(async () => {
        await vi.advanceTimersByTimeAsync(10_000);
      });
      await waitFor(() => {
        expect(mocks.listAiRuns).toHaveBeenCalledTimes(3);
        expect(mocks.getAiRun).toHaveBeenCalledTimes(3);
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(20_000);
      });
      expect(mocks.listAiRuns).toHaveBeenCalledTimes(3);
      expect(mocks.getAiRun).toHaveBeenCalledTimes(3);

      unmount();
    } finally {
      if (originalVisibility) {
        Object.defineProperty(document, 'visibilityState', originalVisibility);
      } else {
        delete (document as { visibilityState?: DocumentVisibilityState }).visibilityState;
      }
      vi.useRealTimers();
    }
  });

  it('指标卡正确渲染数字、副文案与异常提示，并随项目筛选联动请求', async () => {
    mocks.getAiRunMetrics.mockResolvedValue({
      ...defaultMetrics,
      totalRuns: 18,
      runningRuns: 2,
      unknownRuns: 3,
      completionRate: 0.857,
      avgDurationMs: 200_000,
    });
    mount();
    const region = await screen.findByRole('region', { name: '近 7 天运行指标' });
    await waitFor(() => expect(within(region).getByText('18')).toBeVisible());
    expect(within(region).getByText('进行中 2')).toBeVisible();
    expect(within(region).getByText('86%')).toBeVisible();
    expect(within(region).getByText('3')).toBeVisible();
    expect(within(region).getByText('需先核对')).toBeVisible();
    expect(within(region).getByText('3m 20s')).toBeVisible();
    expect(mocks.getAiRunMetrics).toHaveBeenCalledWith(
      { days: 7, projectId: undefined },
      expect.any(AbortSignal),
    );

    fireEvent.change(screen.getByLabelText('按项目筛选'), { target: { value: '2' } });
    await waitFor(() =>
      expect(mocks.getAiRunMetrics).toHaveBeenLastCalledWith(
        { days: 7, projectId: 2 },
        expect.any(AbortSignal),
      ),
    );
  });

  it('指标卡在 null 与 <1s 边界正确格式化，无异常时不展示提示', async () => {
    mocks.getAiRunMetrics.mockResolvedValue({
      ...defaultMetrics,
      totalRuns: 0,
      runningRuns: 0,
      unknownRuns: 0,
      completionRate: null,
      avgDurationMs: null,
    });
    mount();
    const region = await screen.findByRole('region', { name: '近 7 天运行指标' });
    await waitFor(() => expect(within(region).getAllByText('—')).toHaveLength(2));
    expect(within(region).queryByText('需先核对')).not.toBeInTheDocument();
    expect(within(region).queryByText(/进行中/)).not.toBeInTheDocument();
    cleanup();

    mocks.getAiRunMetrics.mockResolvedValue({
      ...defaultMetrics,
      totalRuns: 1,
      runningRuns: 0,
      unknownRuns: 0,
      completionRate: 1,
      avgDurationMs: 420,
    });
    mount();
    const fastRegion = await screen.findByRole('region', { name: '近 7 天运行指标' });
    expect(await within(fastRegion).findByText('<1s')).toBeVisible();
    expect(within(fastRegion).getByText('100%')).toBeVisible();
  });

  it('指标接口失败时静默降级，不阻断主列表', async () => {
    const errorSpy = vi.spyOn(message, 'error');
    mocks.getAiRunMetrics.mockRejectedValue(new ApiRequestError('指标接口异常', 500));
    const { container } = mount();
    expect(await screen.findByRole('button', { name: '批次 A' })).toBeVisible();
    await waitFor(() => expect(mocks.getAiRunMetrics).toHaveBeenCalledTimes(1));
    await waitFor(() =>
      expect(screen.queryByRole('region', { name: '近 7 天运行指标' })).not.toBeInTheDocument(),
    );
    expect(within(container).queryByRole('alert')).not.toBeInTheDocument();
    expect(errorSpy).not.toHaveBeenCalled();
  });

  it('导出诊断包调用接口、清理文件名并触发 Blob 下载与 revokeObjectURL', async () => {
    const createObjectURL = vi
      .spyOn(URL, 'createObjectURL')
      .mockReturnValue('blob:synthetic-diagnostics');
    const revokeObjectURL = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});

    let downloadedName = '';
    const clickSpy = vi
      .spyOn(HTMLAnchorElement.prototype, 'click')
      .mockImplementation(function (this: HTMLAnchorElement) {
        downloadedName = this.download;
      });

    try {
      const targetRun = row(42, 'CT-2026/01?中文', 'SUCCEEDED');
      const diagnostics: AiRunDiagnostics = {
        generatedAt: '2026-12-30T21:50:00Z',
        run: targetRun,
        nodes: [],
        invocations: [{ id: 1, toolName: 'repo.read' }],
        gates: [],
        artifacts: [],
      };
      mocks.listAiRuns.mockResolvedValue([targetRun]);
      mocks.getAiRun.mockResolvedValue({ run: targetRun, nodes: [] });
      mocks.getAiRunDiagnostics.mockResolvedValue(diagnostics);

      mount();
      fireEvent.click(await screen.findByRole('button', { name: 'CT-2026/01?中文' }));
      const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-2026/01?中文' });
      const exportBtn = await within(drawer).findByRole('button', { name: /导出诊断包/ });
      fireEvent.click(exportBtn);

      await waitFor(() => expect(mocks.getAiRunDiagnostics).toHaveBeenCalledWith(42));
      await waitFor(() => expect(createObjectURL).toHaveBeenCalledTimes(1));
      const createdBlob = createObjectURL.mock.calls[0][0] as Blob;
      expect(createdBlob).toBeInstanceOf(Blob);
      expect(createdBlob.type).toContain('application/json');
      expect(downloadedName).toBe('ai-run-CT-202601-diagnostics.json');
      expect(clickSpy).toHaveBeenCalledTimes(1);
      expect(revokeObjectURL).toHaveBeenCalledWith('blob:synthetic-diagnostics');
    } finally {
      clickSpy.mockRestore();
      createObjectURL.mockRestore();
      revokeObjectURL.mockRestore();
    }
  });

  it('导出诊断包失败时展示后端中文错误并恢复按钮状态', async () => {
    const errorSpy = vi.spyOn(message, 'error');
    const targetRun = row(43, 'CT-ERR-EXPORT', 'FAILED');
    mocks.listAiRuns.mockResolvedValue([targetRun]);
    mocks.getAiRun.mockResolvedValue({ run: targetRun, nodes: [] });
    mocks.getAiRunDiagnostics.mockRejectedValue(new ApiRequestError('无权导出该诊断包', 403));

    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'CT-ERR-EXPORT' }));
    const drawer = await screen.findByRole('dialog', { name: '运行详情 CT-ERR-EXPORT' });
    const exportBtn = await within(drawer).findByRole('button', { name: /导出诊断包/ });
    fireEvent.click(exportBtn);

    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('无权导出该诊断包'));
    await waitFor(() =>
      expect(exportBtn.classList.contains('ant-btn-loading')).toBe(false),
    );
  });

});
