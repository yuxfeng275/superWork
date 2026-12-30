import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  DeliveryApiError,
  type DeliveryDetail,
  type DeliveryListResult,
} from '@/services/superwork/deliveryApi';
import DeliveryWorkbenchPage from './index';

const styleSource = readFileSync(resolve(__dirname, 'style.less'), 'utf8');

const mocks = vi.hoisted(() => ({
  params: {} as { id?: string },
  searchParams: new URLSearchParams(),
  historyPush: vi.fn(),
  listProjects: vi.fn(),
  list: vi.fn(),
  create: vi.fn(),
  getDetail: vi.fn(),
  patch: vi.fn(),
  clarify: vi.fn(),
  generatePlan: vi.fn(),
  updatePlan: vi.fn(),
  gate: vi.fn(),
  reconcile: vi.fn(),
  accept: vi.fn(),
  close: vi.fn(),
}));

vi.mock('@umijs/max', () => ({
  useParams: () => mocks.params,
  useSearchParams: () => [mocks.searchParams],
  history: {
    push: mocks.historyPush,
  },
}));

vi.mock('@/services/superwork/deliveryApi', async (importOriginal) => ({
  ...(await importOriginal<
    typeof import('@/services/superwork/deliveryApi')
  >()),
  deliveryApi: {
    listProjects: mocks.listProjects,
    list: mocks.list,
    create: mocks.create,
    getDetail: mocks.getDetail,
    patch: mocks.patch,
    clarify: mocks.clarify,
    generatePlan: mocks.generatePlan,
    updatePlan: mocks.updatePlan,
    gate: mocks.gate,
    reconcile: mocks.reconcile,
    accept: mocks.accept,
    close: mocks.close,
  },
}));

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const sampleList: DeliveryListResult = {
  list: [
    {
      id: 1,
      itemNo: 'DEL-0001',
      projectId: 10,
      projectName: '合拍主仓',
      title: '交付工作台导出方案',
      description: '导出结论',
      templateCode: 'DOC_PLAN',
      stage: 'WAITING_APPROVAL',
      ownerUserId: 1,
      ownerName: '张研发',
      currentRound: 1,
      boundFactCount: 1,
      criteriaTotal: 2,
      criteriaChecked: 0,
      hasUnknown: false,
      version: 2,
    },
  ],
  total: 1,
  page: 1,
  pageSize: 50,
  kpi: {
    total: 3,
    active: 2,
    waitingApproval: 1,
    inAcceptance: 1,
    unknown: 0,
    closed: 1,
  },
};

const baseDetail: DeliveryDetail = {
  id: 1,
  itemNo: 'DEL-0001',
  projectId: 10,
  projectName: '合拍主仓',
  title: '交付工作台导出方案',
  description: '导出结论',
  templateCode: 'DOC_PLAN',
  stage: 'CLARIFYING',
  ownerUserId: 1,
  ownerName: '张研发',
  approverUserId: 2,
  approverName: '李负责',
  repoId: null,
  repoName: null,
  boundFactIds: [11],
  spec: {
    goal: '完成导出方案',
    inScope: ['导出字段'],
    outScope: ['不改旧需求表'],
    criteria: [{ id: 'c-1', text: '字段口径对齐', checked: false }],
    frozen: false,
  },
  clarifyMessages: [],
  planVersions: [],
  rounds: [{ round: 1, stage: 'CLARIFYING', status: 'ACTIVE', comment: '初始化' }],
  currentRound: 1,
  prMergedConfirmed: false,
  auditLog: [
    {
      at: '2026-12-30T10:00:00',
      actorId: 1,
      actorName: '张研发',
      action: 'CREATE',
      detail: '创建交付事项',
    },
  ],
  version: 1,
  shareableFacts: [
    { id: 11, sourceType: 'NOTE', title: '客户确认字段口径', digest: '口径' },
  ],
  repos: [],
  members: [{ id: 1, projectId: 10, userId: 2, realName: '李负责' }],
  capabilities: { canWrite: true, canApprove: true, isProjectManager: true },
};

describe('DeliveryWorkbenchPage', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.params = {};
    mocks.searchParams = new URLSearchParams();
    mocks.listProjects.mockResolvedValue([
      { id: 10, name: '合拍主仓', canWrite: true },
    ]);
    mocks.list.mockResolvedValue(sampleList);
  });

  afterEach(() => {
    vi.useRealTimers();
    cleanup();
  });

  it('列表/看板切换、KPI 筛选与竞态守卫正常工作', async () => {
    const firstReq = deferred<DeliveryListResult>();
    const secondReq = deferred<DeliveryListResult>();
    mocks.list
      .mockReturnValueOnce(firstReq.promise)
      .mockReturnValueOnce(secondReq.promise);

    render(<DeliveryWorkbenchPage />);

    // 触发 KPI 筛选产生第二次请求，先返回第二次，再返回过期的第一次
    fireEvent.click(screen.getByText('待人工拍板'));
    await act(async () => {
      secondReq.resolve({
        ...sampleList,
        list: [{ ...sampleList.list[0], title: '最新待拍板事项' }],
      });
    });
    await screen.findByText('最新待拍板事项');

    await act(async () => {
      firstReq.resolve({
        ...sampleList,
        list: [{ ...sampleList.list[0], title: '过期旧结果' }],
      });
    });
    expect(screen.queryByText('过期旧结果')).toBeNull();
    expect(screen.getByText('最新待拍板事项')).toBeTruthy();

    // 切换到看板视图
    fireEvent.click(screen.getByText('看板视图'));
    expect(screen.getByText('草稿与澄清')).toBeTruthy();
    expect(screen.getByText('执行与待验收')).toBeTruthy();
  });

  it('支持不强绑代码仓新建交付事项草稿', async () => {
    mocks.create.mockResolvedValue({ ...baseDetail, id: 88, itemNo: 'DEL-0088' });

    render(<DeliveryWorkbenchPage />);
    await screen.findByText('DEL-0001');

    fireEvent.click(screen.getByText('新建交付事项'));
    const titleInput = await screen.findByPlaceholderText('简明描述要交付的工作事项');
    fireEvent.change(titleInput, { target: { value: '独立草稿事项' } });
    fireEvent.click(screen.getByText('创建并进入工作台'));

    await waitFor(() => {
      expect(mocks.create).toHaveBeenCalledWith(
        expect.objectContaining({
          projectId: 10,
          title: '独立草稿事项',
          templateCode: 'CODE_BACKEND',
        }),
      );
      expect(mocks.historyPush).toHaveBeenCalledWith('/delivery/88');
    });
  });

  it('详情页打通澄清、生成方案、拍板批准、Checklist 勾选与终验收回写', async () => {
    mocks.params = { id: '1' };
    mocks.getDetail.mockResolvedValue(baseDetail);

    const clarifiedDetail: DeliveryDetail = {
      ...baseDetail,
      version: 2,
      clarifyMessages: [
        {
          id: 'm1',
          role: 'USER',
          actorName: '张研发',
          content: '确认边界',
          referencedFactIds: [],
          createdAt: '2026-12-30T10:05:00',
        },
      ],
    };
    mocks.clarify.mockResolvedValue(clarifiedDetail);

    const plannedDetail: DeliveryDetail = {
      ...clarifiedDetail,
      stage: 'WAITING_APPROVAL',
      version: 3,
      spec: { ...baseDetail.spec, frozen: true },
      planVersions: [
        {
          version: 1,
          round: 1,
          summary: 'v1 方案摘要',
          changes: [{ target: '导出模块', action: '新增接口', reason: '对齐口径' }],
          impacts: [{ area: '文档', risk: '无线上影响', rollback: '可撤销' }],
          tests: '逐项核对',
          factIds: [11],
          artifactId: 501,
          createdAt: '2026-12-30T10:06:00',
        },
      ],
    };
    mocks.generatePlan.mockResolvedValue(plannedDetail);

    const inAcceptDetail: DeliveryDetail = {
      ...plannedDetail,
      stage: 'IN_ACCEPTANCE',
      version: 4,
      docDelivery: {
        mode: 'DOC_PLAN',
        modeLabel: '结构化文档交付',
        title: '[DEL-0001 交付稿] 交付工作台导出方案',
        summary: 'v1 方案摘要',
        sections: [{ heading: '交付目标', content: '完成导出方案' }],
        factIds: [11],
        artifactId: 502,
        generatedAt: '2026-12-30T10:07:00',
      },
    };
    mocks.gate.mockResolvedValue(inAcceptDetail);

    const checkedDetail: DeliveryDetail = {
      ...inAcceptDetail,
      version: 5,
      spec: {
        ...inAcceptDetail.spec,
        criteria: [{ id: 'c-1', text: '字段口径对齐', checked: true }],
      },
    };
    mocks.patch.mockResolvedValue(checkedDetail);

    const closedDetail: DeliveryDetail = {
      ...checkedDetail,
      stage: 'CLOSED',
      version: 6,
      writtenFactId: 888,
      writebackTitle: '【交付结单】交付工作台导出方案',
    };
    mocks.accept.mockResolvedValue(closedDetail);

    render(<DeliveryWorkbenchPage />);
    await screen.findByText('02 对话澄清');

    // 1. 发送澄清并等待消息渲染完成
    const clarifyInput = screen.getByPlaceholderText(
      '输入澄清说明或问题，支持 @[fact:id] 锚点',
    );
    fireEvent.change(clarifyInput, { target: { value: '确认边界' } });
    fireEvent.click(screen.getByText('发送'));
    await screen.findByText('确认边界');
    await waitFor(() => expect(mocks.clarify).toHaveBeenCalled());

    // 2. 冻结规格并生成方案 -> 自动推进到阶段 04 拍板
    fireEvent.click(screen.getByText('冻结规格并生成方案'));
    await screen.findByText('04 人工拍板闸门（Plan Gate）');

    // 3. 人工拍板批准 -> 自动推进到阶段 06 终验收
    fireEvent.click(screen.getByText('批准执行'));
    await screen.findByText('06 终验收与结论回写');

    // 未勾选 Checklist 时终验收按钮禁用
    const acceptBtn = screen
      .getByText('确认终验收并回写项目空间')
      .closest('button') as HTMLButtonElement;
    expect(acceptBtn.disabled).toBe(true);

    // 4. 勾选 Checklist 并终验收 -> 归档并展示已回写事实 ID
    fireEvent.click(screen.getByLabelText('字段口径对齐'));
    await waitFor(() => {
      expect(mocks.patch).toHaveBeenCalled();
      expect(acceptBtn.disabled).toBe(false);
      expect(acceptBtn.classList.contains('ant-btn-loading')).toBe(false);
    });

    fireEvent.click(acceptBtn);
    await screen.findByText(/已回写项目事实 #888/);
  });

  it('样式包含深色主题、Portal 深色安全类与语义色变量', () => {
    expect(styleSource).toContain(":global([data-theme='dark'])");
    expect(styleSource).toContain('.dwPortal');
    expect(styleSource).toContain('--dw-accent');
    expect(styleSource).toContain('prefers-reduced-motion');
  });

  it('遇到 409 并发冲突时自动重新拉取最新详情', async () => {
    mocks.params = { id: '1' };
    mocks.getDetail
      .mockResolvedValueOnce(baseDetail)
      .mockResolvedValueOnce({
        ...baseDetail,
        title: '远端已更新标题',
        version: 9,
      });
    mocks.generatePlan.mockRejectedValueOnce(
      new DeliveryApiError('该交付事项已被其他人更新', 409),
    );

    render(<DeliveryWorkbenchPage />);
    await screen.findByText('02 对话澄清');

    fireEvent.click(screen.getByText('冻结规格并生成方案'));
    await screen.findByText('远端已更新标题');
    expect(mocks.getDetail).toHaveBeenCalledTimes(2);
  });

  it('执行阶段拦截危险 mrUrl（仅允许带主机的 http/https）', async () => {
    mocks.params = { id: '1' };
    mocks.getDetail.mockResolvedValue({
      ...baseDetail,
      stage: 'EXECUTING',
      currentRunId: 70,
      runSnapshot: {
        runId: 70,
        runNo: 'RUN-70',
        status: 'RUNNING',
        hasUnknown: false,
        nodes: [
          {
            id: 1,
            nodeKey: 'code_exec',
            executorKind: 'pi-runner',
            status: 'RUNNING',
          },
          {
            id: 2,
            nodeKey: 'legacy_exec',
            executorKind: 'loopforge',
            status: 'SUCCEEDED',
          },
        ],
        artifacts: [
          {
            id: 1,
            kind: 'PATCH',
            title: '恶意链接制品',
            status: 'IN_REVIEW',
            branch: 'ai/run-70',
            mrUrl: 'https:alert(1)',
          },
          {
            id: 2,
            kind: 'PATCH',
            title: '安全链接制品',
            status: 'IN_REVIEW',
            branch: 'ai/run-70',
            mrUrl: 'https://git.example.com/org/repo/pull/70',
          },
        ],
      },
    });

    render(<DeliveryWorkbenchPage />);
    await screen.findByText('05 执行与评审产出');
    expect(
      screen.getByText(/代码交付走内置编码沙箱（Pi 沙箱/),
    ).toBeTruthy();
    expect(screen.getByText(/Pi 沙箱$/)).toBeTruthy();
    expect(screen.getByText(/历史沙箱 \(LoopForge\)/)).toBeTruthy();

    const links = screen.getAllByText('打开 Draft PR');
    expect(links).toHaveLength(1);
    expect(links[0].getAttribute('href')).toBe(
      'https://git.example.com/org/repo/pull/70',
    );
  });

  it('双击防重锁拦截并发重复提交，且切单竞态丢弃过期详情响应', async () => {
    // 1. 双击防重
    mocks.params = { id: '1' };
    mocks.getDetail.mockResolvedValueOnce(baseDetail);
    const pendingPlan = deferred<DeliveryDetail>();
    mocks.generatePlan.mockReturnValueOnce(pendingPlan.promise);

    const { rerender } = render(<DeliveryWorkbenchPage />);
    await screen.findByText('02 对话澄清');

    const btn = screen.getByText('冻结规格并生成方案');
    fireEvent.click(btn);
    fireEvent.click(btn);
    expect(mocks.generatePlan).toHaveBeenCalledTimes(1);

    // 2. 切换 itemId 竞态：切到 id=2 后，id=2 先返回，旧 id=1 晚返回不得覆盖
    const slowDetail1 = deferred<DeliveryDetail>();
    const fastDetail2 = deferred<DeliveryDetail>();
    mocks.getDetail.mockReset();
    mocks.getDetail
      .mockReturnValueOnce(fastDetail2.promise)
      .mockReturnValueOnce(slowDetail1.promise);

    mocks.params = { id: '2' };
    rerender(<DeliveryWorkbenchPage />);

    await act(async () => {
      fastDetail2.resolve({ ...baseDetail, id: 2, itemNo: 'DEL-0002', title: '新事项二' });
    });
    await screen.findByText('新事项二');

    await act(async () => {
      pendingPlan.resolve({ ...baseDetail, id: 1, title: '旧事项一突变结果' });
    });
    expect(screen.queryByText('旧事项一突变结果')).toBeNull();
    expect(screen.getByText('新事项二')).toBeTruthy();
  });

  it('EXECUTING 阶段每 15s 自动轻量轮询，离开阶段或卸载即停止', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      mocks.params = { id: '1' };
      const snapshot = {
        runId: 70,
        runNo: 'RUN-70',
        status: 'RUNNING',
        hasUnknown: false,
        nodes: [],
        artifacts: [],
      };
      const executingDetail: DeliveryDetail = {
        ...baseDetail,
        stage: 'EXECUTING',
        currentRunId: 70,
        runSnapshot: snapshot,
      };
      const acceptanceDetail: DeliveryDetail = {
        ...executingDetail,
        stage: 'IN_ACCEPTANCE',
        runSnapshot: {
          ...snapshot,
          status: 'SUCCEEDED',
        },
      };
      mocks.getDetail.mockReset();
      mocks.getDetail
        .mockResolvedValueOnce(executingDetail)
        .mockResolvedValueOnce(executingDetail)
        .mockResolvedValueOnce(acceptanceDetail);

      const { unmount } = render(<DeliveryWorkbenchPage />);
      await screen.findByText('05 执行与评审产出');
      expect(mocks.getDetail).toHaveBeenCalledTimes(1);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(15_000);
      });
      await waitFor(() => expect(mocks.getDetail).toHaveBeenCalledTimes(2));

      await act(async () => {
        await vi.advanceTimersByTimeAsync(15_000);
      });
      await waitFor(() => expect(mocks.getDetail).toHaveBeenCalledTimes(3));

      // 已离开 EXECUTING，继续推进时间不应再触发轮询
      await act(async () => {
        await vi.advanceTimersByTimeAsync(30_000);
      });
      expect(mocks.getDetail).toHaveBeenCalledTimes(3);

      unmount();
    } finally {
      vi.clearAllTimers();
      vi.useRealTimers();
    }
  });
});
