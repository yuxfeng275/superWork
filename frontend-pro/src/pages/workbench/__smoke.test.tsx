import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError, type AiBrief } from '@/services/superwork/api';

const mocks = vi.hoisted(() => ({
  getRequirements: vi.fn(),
  getTaskOverview: vi.fn(),
  getDefectOverview: vi.fn(),
  getKeyMatters: vi.fn(),
  getSalesOpportunities: vi.fn(),
  getQuotations: vi.fn(),
  getMyBriefs: vi.fn(),
  getMyReviews: vi.fn(),
  getProjects: vi.fn(),
  getProjectFactsSummary: vi.fn(),
  listAiRuns: vi.fn(),
  decideArtifact: vi.fn(),
  applyArtifact: vi.fn(),
  listProjectFacts: vi.fn(),
  getAiProactiveSuggestions: vi.fn(),
  getAiProactiveStats: vi.fn(),
  acceptAiProactive: vi.fn(),
  dismissAiProactive: vi.fn(),
  getMyConfirmations: vi.fn(),
  batchConfirmations: vi.fn(),
}));

const navigateMock = vi.fn();
const routeMock = { key: 'workbench-source', state: undefined as unknown };
vi.mock('@umijs/max', () => ({
  useNavigate: () => navigateMock,
  useLocation: () => routeMock,
  Link: ({
    to,
    children,
    ...props
  }: {
    to: string;
    children: React.ReactNode;
  }) => (
    <a href={to} {...props}>
      {children}
    </a>
  ),
  useModel: () => ({
    initialState: { currentUser: { realName: '姜涛', role: 'admin' } },
  }),
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/services/superwork/api')>()),
  superworkApi: {
    getRequirements: mocks.getRequirements,
    getTaskOverview: mocks.getTaskOverview,
    getDefectOverview: mocks.getDefectOverview,
    getKeyMatters: mocks.getKeyMatters,
    getSalesOpportunities: mocks.getSalesOpportunities,
    getQuotations: mocks.getQuotations,
    getMyBriefs: mocks.getMyBriefs,
    getMyReviews: mocks.getMyReviews,
    getProjects: mocks.getProjects,
    getProjectFactsSummary: mocks.getProjectFactsSummary,
    listAiRuns: mocks.listAiRuns,
    decideArtifact: mocks.decideArtifact,
    applyArtifact: mocks.applyArtifact,
    listProjectFacts: mocks.listProjectFacts,
    getAiProactiveSuggestions: mocks.getAiProactiveSuggestions,
    getAiProactiveStats: mocks.getAiProactiveStats,
    acceptAiProactive: mocks.acceptAiProactive,
    dismissAiProactive: mocks.dismissAiProactive,
    getMyConfirmations: mocks.getMyConfirmations,
    batchConfirmations: mocks.batchConfirmations,
  },
}));

import WorkbenchPage from './index';

describe('WorkbenchPage smoke', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    sessionStorage.clear();
    routeMock.key = 'workbench-source';
    routeMock.state = undefined;
    mocks.getRequirements.mockResolvedValue({
      records: [
        {
          id: 8,
          title: '会员中心改版',
          status: '开发中',
          priority: '高',
          projectName: '全渠道云',
          owner: '姜涛',
          reqNo: 'REQ-8',
        },
        {
          id: 9,
          title: '结算对账',
          status: '待上线',
          priority: '中',
          projectName: '财务',
          owner: '李雷',
          reqNo: 'REQ-9',
        },
      ],
    });
    mocks.getTaskOverview.mockResolvedValue({
      tasks: [
        {
          recordKey: 't-1',
          title: '接口联调',
          overdueIncomplete: true,
          assigneeName: '王工',
          projectName: '全渠道云',
        },
      ],
      summary: { inProgressCount: 12, pendingCount: 4 },
    });
    mocks.getDefectOverview.mockResolvedValue({
      summary: { inProgressCount: 3 },
      records: [],
    });
    mocks.getKeyMatters.mockResolvedValue([
      {
        id: 20,
        title: '常规版本发版',
        status: '推进中',
        ownerName: '李雷',
        progress: 80,
      },
      {
        id: 21,
        title: '飞鹤周会事项',
        status: '有风险',
        ownerName: '姜涛',
        progress: 40,
      },
    ]);
    mocks.getSalesOpportunities.mockResolvedValue([
      {
        id: 12,
        name: '飞鹤-SCRM系统采购',
        customer: '飞鹤乳业',
        status: '方案报价',
        nextFollowUp: '今天 10:00',
      },
    ]);
    mocks.getQuotations.mockResolvedValue([
      { id: 88, quotationNo: 'QT-001', status: 'DRAFT' },
    ]);
    mocks.getMyBriefs.mockResolvedValue([]);
    mocks.getMyReviews.mockResolvedValue([]);
    mocks.getProjects.mockResolvedValue({ records: [], total: 0 });
    mocks.getProjectFactsSummary.mockResolvedValue({
      ungrouped: 0,
      ungroupedFiles: 0,
      isolated: null,
      thisWeekZero: false,
    });
    mocks.listAiRuns.mockResolvedValue([]);
    mocks.decideArtifact.mockResolvedValue({ id: 1, status: 'APPROVED' });
    mocks.applyArtifact.mockResolvedValue({ id: 1, status: 'APPLIED' });
    mocks.listProjectFacts.mockResolvedValue([]);
    mocks.getAiProactiveSuggestions.mockResolvedValue([]);
    mocks.getAiProactiveStats.mockResolvedValue(undefined);
    mocks.getMyConfirmations.mockResolvedValue({
      queue: { gates: [], artifacts: [] },
      lowRiskCount: 0,
    });
    mocks.batchConfirmations.mockResolvedValue({ approved: 1, failures: [] });
    mocks.acceptAiProactive.mockResolvedValue(undefined);
    mocks.dismissAiProactive.mockResolvedValue(undefined);
  });

  it('renders 2x2 Apple widgets, header actions, and removes redundant panels', async () => {
    render(<WorkbenchPage />);

    expect(await screen.findByText('飞鹤周会事项')).toBeInTheDocument();
    expect(
      Array.from(
        document.querySelectorAll('.sw-wb-widgets .sw-wb-widget-label'),
      ).map((node) => node.textContent),
    ).toEqual(['逾期任务', '风险大事儿', '跟进中商机', '进行中需求']);

    expect(screen.getByText('进行中 12 · 待开始 4')).toBeInTheDocument();
    expect(screen.getByText('报价草稿 1')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /BU 驾驶舱/ })).toHaveAttribute(
      'href',
      '/statistics',
    );
    expect(screen.queryByText('功能入口')).toBeNull();
    expect(screen.queryByText('今日关注')).toBeNull();
  });

  it('switches business focus tabs between 大事儿, 商机 and 需求 with risk items prioritized', async () => {
    render(<WorkbenchPage />);

    // 默认展示「大事儿」，且有风险事项排在推进中之前
    const riskItem = await screen.findByText('飞鹤周会事项');
    const normalItem = screen.getByText('常规版本发版');
    expect(
      riskItem.compareDocumentPosition(normalItem) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    expect(screen.getByRole('link', { name: /查看全部大事儿/ })).toHaveAttribute(
      'href',
      '/key-matters',
    );

    // 切换到「商机」
    fireEvent.click(screen.getByRole('tab', { name: '商机' }));
    expect(screen.getByText('飞鹤-SCRM系统采购')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /查看全部商机/ })).toHaveAttribute(
      'href',
      '/opportunities',
    );

    // 切换到「需求」
    fireEvent.click(screen.getByRole('tab', { name: '需求' }));
    expect(screen.getByText('会员中心改版')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /查看全部需求/ })).toHaveAttribute(
      'href',
      '/requirements',
    );
  });

  it('collapses empty brief and sync-check into a silent bar with intake stats', async () => {
    mocks.getProjects.mockResolvedValue({
      records: [{ id: 5, name: '全渠道云' }],
      total: 1,
    });
    mocks.getProjectFactsSummary.mockResolvedValue({
      ungrouped: 3,
      ungroupedFiles: 2,
      isolated: null,
      thisWeekZero: true,
    });

    render(<WorkbenchPage />);

    expect(
      await screen.findByText('今日暂无新晨报与下班交接'),
    ).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '3 封邮件' })).toHaveAttribute(
      'href',
      '/emails?ungrouped=1',
    );
    expect(screen.getByRole('link', { name: '2 个待补文件' })).toHaveAttribute(
      'href',
      '/projects',
    );
    expect(screen.getByText(/本周 0 新事实：全渠道云/)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '去项目投递' })).toHaveAttribute(
      'href',
      '/projects',
    );
    expect(
      screen.getByRole('button', { name: '刷新晨报' }),
    ).toBeInTheDocument();
  });

  it('renders AI proactive suggestions and handles apply, target and dismiss', async () => {
    mocks.getAiProactiveSuggestions.mockResolvedValue([
      {
        id: 'sug-1',
        title: '整理飞鹤周报草稿',
        body: '已汇总本周 5 条进展',
        prompt: '帮我整理飞鹤周报',
        targetPath: '/weekly-report',
      },
      {
        id: 'sug-2',
        title: '跟进结算对账上线风险',
        prompt: '检查结算对账风险',
      },
      {
        id: 'sug-3',
        title: '起草客户回访提纲',
        prompt: '帮我起草客户回访提纲',
        draft: '请基于本周进展起草回访提纲',
      },
    ]);
    mocks.getAiProactiveStats.mockResolvedValue({
      days: 7,
      done: 4,
      dismissed: 1,
      adoptRate: 80,
      noiseRate: 20,
    });

    render(<WorkbenchPage />);

    expect(await screen.findByText('整理飞鹤周报草稿')).toBeInTheDocument();
    expect(
      screen.getByText(/近 7 天 · 采纳 80% · 忽略 20%/),
    ).toBeInTheDocument();

    fireEvent.click(screen.getAllByRole('button', { name: '忽略' })[1]);
    expect(mocks.dismissAiProactive).toHaveBeenCalledWith('sug-2');
    expect(screen.queryByText('跟进结算对账上线风险')).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: '去处理' }));
    expect(mocks.acceptAiProactive).toHaveBeenCalledWith('sug-1');
    expect(navigateMock).toHaveBeenCalledWith('/weekly-report');

    fireEvent.click(screen.getByRole('button', { name: /去\s*做/ }));
    expect(mocks.acceptAiProactive).toHaveBeenCalledWith('sug-3');
    expect(navigateMock).toHaveBeenCalledWith(
      `/ai-assistant?prefill=${encodeURIComponent('请基于本周进展起草回访提纲')}`,
    );
  });

  it('does not flash empty brief/sync bar while either request is still loading', async () => {
    let resolveSync!: (rows: unknown[]) => void;
    mocks.getMyBriefs.mockResolvedValueOnce([]);
    mocks.listAiRuns.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveSync = resolve;
      }),
    );

    const { unmount } = render(<WorkbenchPage />);

    expect(
      await screen.findByText('正在同步今日晨报与下班交接…'),
    ).toBeInTheDocument();
    expect(screen.queryByText('今日暂无新晨报与下班交接')).toBeNull();
    expect(screen.queryByRole('link', { name: '去项目投递' })).toBeNull();

    await act(async () => resolveSync([]));
    expect(
      await screen.findByText('今日暂无新晨报与下班交接'),
    ).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '去项目投递' })).toBeInTheDocument();
    unmount();

    // 交接先返回数据而晨报仍在加载：展示「正在同步今日晨报…」，完成后才展示「今日暂无新晨报」
    let resolveBrief!: (rows: AiBrief[]) => void;
    mocks.getMyBriefs.mockReturnValueOnce(
      new Promise<AiBrief[]>((resolve) => {
        resolveBrief = resolve;
      }),
    );
    mocks.listAiRuns.mockResolvedValueOnce([
      {
        id: 98,
        kind: 'SYNC_CHECK',
        sopCode: 'fact-sync',
        sopVersion: 1,
        projectId: 5,
        ownerUserId: 7,
        bizDate: '2026-09-02',
        triggerSource: 'AUTOLOOP',
        status: 'SUCCEEDED',
        epoch: 1,
        attempt: 0,
        summary: JSON.stringify({ state: 'READY', message: '资料可用' }),
      },
    ]);

    render(<WorkbenchPage />);
    expect(await screen.findByText('正在同步今日晨报…')).toBeInTheDocument();
    expect(screen.queryByText('今日暂无新晨报')).toBeNull();

    await act(async () => resolveBrief([]));
    expect(await screen.findByText('今日暂无新晨报')).toBeInTheDocument();
  });

  it('renders three brief items and uses safe actions for internal and external links', async () => {
    mocks.getMyBriefs.mockResolvedValue([
      {
        id: 1,
        userId: 7,
        briefDate: '2026-09-01',
        content: JSON.stringify({
          items: [
            {
              title: '先回飞鹤报价邮件',
              why: '客户今天等方案',
              links: [
                '/quotations/88?focus=ready#approval',
                '/quotations/88/?focus=ready#approval',
                `${window.location.origin}/meetings/17`,
                'https://example.com/quotations/88',
                'javascript:alert(1)',
                '//example.com/unsafe',
                '/system/users',
              ],
            },
            { title: '确认结算对账上线窗口', why: '需求已待上线' },
            { title: '跟接口联调进度', why: '任务已逾期' },
            { title: '第四条不该出现', why: '超出三条' },
          ],
        }),
      },
    ]);

    render(<WorkbenchPage />);

    expect(await screen.findByText('今日安排（AI 晨报）')).toBeInTheDocument();
    expect(await screen.findByText('先回飞鹤报价邮件')).toBeInTheDocument();
    expect(screen.getByText('客户今天等方案')).toBeInTheDocument();
    expect(screen.queryByText('第四条不该出现')).toBeNull();
    const quote = screen.getByRole('link', { name: '查看报价单' });
    expect(quote).toHaveAttribute(
      'href',
      '/quotations/88?focus=ready#approval',
    );
    expect(quote).not.toHaveAttribute('target');
    expect(screen.getByRole('link', { name: '查看会议' })).toHaveAttribute(
      'href',
      '/meetings/17',
    );
    const external = screen.getByRole('link', {
      name: '打开外部资料（example.com）',
    });
    expect(external).toHaveAttribute(
      'href',
      'https://example.com/quotations/88',
    );
    expect(external).toHaveAttribute('rel', 'noopener noreferrer');
    expect(
      screen.queryByText('https://example.com/quotations/88'),
    ).not.toBeInTheDocument();
    const list = quote.closest('ul');
    expect(list?.querySelectorAll('a')).toHaveLength(3);
    fireEvent.click(quote);
    expect(navigateMock).toHaveBeenCalledWith(
      '/quotations/88?focus=ready#approval',
      {
        state: {
          briefReturn: expect.objectContaining({
            sourceKey: 'workbench-source',
            itemKey: expect.stringMatching(/^1-\d+-1$/),
            actionKey: expect.stringMatching(/^\d+$/),
          }),
        },
      },
    );
  });

  const savedBrief = (): AiBrief => ({
    id: 1,
    userId: 7,
    briefDate: '2026-09-01',
    content: JSON.stringify({
      items: [
        {
          title: '先看这条晨报',
          why: '这是已读内容',
          links: ['/weekly-report?week=2026-08-31'],
        },
      ],
    }),
  });

  it('后台刷新及临时失败都保留已有晨报节点、焦点和链接', async () => {
    let fail!: (reason: ApiRequestError) => void;
    const refresh = new Promise<AiBrief[]>((_resolve, reject) => {
      fail = reject;
    });
    mocks.getMyBriefs
      .mockResolvedValueOnce([savedBrief()])
      .mockReturnValueOnce(refresh);
    render(<WorkbenchPage />);

    const action = await screen.findByRole('link', { name: '查看周报' });
    action.focus();
    fireEvent.click(screen.getByRole('button', { name: '刷新晨报' }));
    expect(screen.getByRole('link', { name: '查看周报' })).toBe(action);
    expect(action).toHaveFocus();
    await act(async () => fail(new ApiRequestError('synthetic offline', 0)));

    expect(await screen.findByText('已保留上次加载的安排。')).toBeVisible();
    expect(screen.getByRole('link', { name: '查看周报' })).toBe(action);
    expect(action).toHaveFocus();
  });

  it('成功刷新在前面插入条目时仍跟住原晨报，原条目移除后才回到刷新', async () => {
    const a = { title: '原先第一项', links: ['/requirements/8'] };
    const b = { title: '正阅读的第二项', links: ['/meetings/15'] };
    const c = { title: '新增在最前面', links: ['/quotations/3'] };
    const brief = (items: unknown[]) => ({
      ...savedBrief(),
      content: JSON.stringify({ items }),
    });
    mocks.getMyBriefs
      .mockResolvedValueOnce([brief([a, b])])
      .mockResolvedValueOnce([brief([c, a, b])])
      .mockResolvedValueOnce([brief([c, a])]);
    const { container } = render(
      <div className="ant-pro-layout-content">
        <WorkbenchPage />
      </div>,
    );
    const scroll = container.firstElementChild as HTMLElement;
    const refresh = screen.getByRole('button', { name: '刷新晨报' });
    const second = await screen.findByRole('link', { name: '查看会议' });
    const entry = second.closest('li') as HTMLElement;
    vi.spyOn(entry, 'getBoundingClientRect').mockImplementation(
      () =>
        new DOMRect(
          0,
          screen.queryByText('新增在最前面') ? 140 : 100,
          320,
          42,
        ),
    );
    scroll.scrollTop = 70;
    second.focus();

    fireEvent.click(refresh);
    expect(await screen.findByText('新增在最前面')).toBeVisible();
    expect(screen.getByRole('link', { name: '查看会议' })).toBe(second);
    expect(second).toHaveFocus();
    expect(scroll.scrollTop).toBe(110);
    await waitFor(() => expect(refresh).not.toHaveClass('ant-btn-loading'));

    fireEvent.click(refresh);
    await waitFor(() => expect(mocks.getMyBriefs).toHaveBeenCalledTimes(3));
    await waitFor(() =>
      expect(
        screen.queryByRole('link', { name: '查看会议' }),
      ).not.toBeInTheDocument(),
    );
    expect(refresh).toHaveFocus();
  });

  it('浏览器返回重新读取权限后，把焦点还给原晨报动作', async () => {
    mocks.getMyBriefs.mockResolvedValue([savedBrief()]);
    const previous = render(<WorkbenchPage />);
    const link = await screen.findByRole('link', { name: '查看周报' });
    fireEvent.click(link);
    previous.unmount();

    let approve!: (briefs: AiBrief[]) => void;
    mocks.getMyBriefs.mockReturnValueOnce(
      new Promise<AiBrief[]>((resolve) => {
        approve = resolve;
      }),
    );
    const firstReturn = render(<WorkbenchPage />);
    expect(
      screen.queryByRole('link', { name: '查看周报' }),
    ).not.toBeInTheDocument();

    await act(async () => approve([savedBrief()]));
    const restored = await screen.findByRole('link', { name: '查看周报' });
    expect(restored).toHaveFocus();
    expect(
      sessionStorage.getItem('sw-morning-brief-return:workbench-source'),
    ).toBeTruthy();
    firstReturn.unmount();

    render(<WorkbenchPage />);
    expect(await screen.findByRole('link', { name: '查看周报' })).toHaveFocus();
    expect(mocks.getMyBriefs).toHaveBeenCalledTimes(3);
  });

  it('返回时已无权限，不恢复原晨报正文及动作', async () => {
    mocks.getMyBriefs
      .mockResolvedValueOnce([savedBrief()])
      .mockRejectedValueOnce(new ApiRequestError('synthetic denied', 200, 404));
    const previous = render(<WorkbenchPage />);
    fireEvent.click(await screen.findByRole('link', { name: '查看周报' }));
    previous.unmount();

    render(<WorkbenchPage />);
    expect(await screen.findByText('晨报已不可查看。')).toBeVisible();
    expect(
      screen.queryByRole('link', { name: '查看周报' }),
    ).not.toBeInTheDocument();
  });

  it.each([
    [401, undefined],
    [403, undefined],
    [200, 403],
    [200, 404],
  ])(
    '明确拒绝时移除旧晨报正文与链接（HTTP %s、业务码 %s）',
    async (status, code) => {
      mocks.getMyBriefs
        .mockResolvedValueOnce([savedBrief()])
        .mockRejectedValueOnce(
          new ApiRequestError('synthetic denied', status, code),
        );
      render(<WorkbenchPage />);

      await screen.findByText('先看这条晨报');
      fireEvent.click(screen.getByRole('button', { name: '刷新晨报' }));
      await waitFor(() =>
        expect(screen.getByText('晨报已不可查看。')).toBeVisible(),
      );
      expect(screen.queryByText('这是已读内容')).not.toBeInTheDocument();
      expect(
        screen.queryByRole('link', { name: '查看周报' }),
      ).not.toBeInTheDocument();
    },
  );

  it('renders pending artifact reviews with kind labels and decide buttons', async () => {
    mocks.getMyReviews.mockImplementation((status?: string) =>
      Promise.resolve(
        status === 'APPROVED'
          ? [
              {
                id: 41,
                kind: 'PLAN',
                title: '回款口径对齐方案（已通过）',
                status: 'APPROVED',
              },
            ]
          : [
              {
                id: 31,
                kind: 'PLAN',
                title: '会员中心改版方案',
                status: 'IN_REVIEW',
              },
              {
                id: 32,
                kind: 'PATCH',
                title: '修复对账空值',
                status: 'IN_REVIEW',
              },
            ],
      ),
    );

    render(<WorkbenchPage />);

    expect(await screen.findByText('待你拍板')).toBeInTheDocument();
    expect(await screen.findByText('会员中心改版方案')).toBeInTheDocument();
    expect(screen.getByText('方案')).toBeInTheDocument();
    expect(screen.getByText('补丁')).toBeInTheDocument();
    expect(
      screen.getAllByRole('button', { name: /通\s*过/ }).length,
    ).toBeGreaterThan(0);
    expect(
      screen.getAllByRole('button', { name: /驳\s*回/ }).length,
    ).toBeGreaterThan(0);

    fireEvent.click(screen.getAllByRole('button', { name: /通\s*过/ })[0]);
    await waitFor(() =>
      expect(mocks.decideArtifact).toHaveBeenCalledWith(31, true, undefined),
    );
  });

  it('validates required reject reason in modal before submitting rejection', async () => {
    mocks.getMyReviews.mockImplementation((status?: string) =>
      Promise.resolve(
        status === 'APPROVED'
          ? []
          : [
              {
                id: 35,
                kind: 'PLAN',
                title: '待驳回的接口方案',
                status: 'IN_REVIEW',
              },
            ],
      ),
    );

    render(<WorkbenchPage />);

    expect(await screen.findByText('待驳回的接口方案')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /驳\s*回/ }));

    expect(
      await screen.findByText('驳回：待驳回的接口方案'),
    ).toBeInTheDocument();

    // 空原因提交时拦截，不调用 decideArtifact
    fireEvent.click(screen.getByRole('button', { name: /确认驳回/ }));
    expect(mocks.decideArtifact).not.toHaveBeenCalled();

    // 填写原因后提交
    const textarea = screen.getByPlaceholderText(
      '写清驳回原因，产出人据此返工（必填）',
    );
    fireEvent.change(textarea, { target: { value: '缺少回滚步骤与接口幂等说明' } });
    fireEvent.click(screen.getByRole('button', { name: /确认驳回/ }));

    await waitFor(() =>
      expect(mocks.decideArtifact).toHaveBeenCalledWith(
        35,
        false,
        '缺少回滚步骤与接口幂等说明',
      ),
    );
  });

  it('opens the artifact detail drawer with full content and evidence', async () => {
    mocks.getMyReviews.mockImplementation((status?: string) =>
      Promise.resolve(
        status === 'APPROVED'
          ? []
          : [
              {
                id: 61,
                kind: 'PLAN',
                title: '对账口径对齐方案',
                status: 'IN_REVIEW',
                projectId: 5,
                ownerUserId: 9,
                createdAt: '2026-09-02T08:00:00',
                content:
                  '第一段：口径统一到 T+1 出账。\n第二段：差异需人工复核。',
                evidence: JSON.stringify([101, 999]),
              },
            ],
      ),
    );
    mocks.listProjectFacts.mockResolvedValue([
      {
        id: 101,
        projectId: 5,
        sourceType: 'CHAT_EXPORT',
        title: '财务群对账口径',
        happenedAt: '2026-09-01T10:00:00',
        sourceRef: 'https://example.com/chat/1',
      },
    ]);

    render(<WorkbenchPage />);

    fireEvent.click(await screen.findByText('对账口径对齐方案'));

    expect(
      await screen.findByText(/口径统一到 T\+1 出账/),
    ).toBeInTheDocument();
    expect(screen.getByText(/证据/)).toBeInTheDocument();
    expect(await screen.findByText('财务群对账口径')).toBeInTheDocument();
    expect(screen.getByText('fact#999（不可见或已删除）')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '查看原文' })).toHaveAttribute(
      'href',
      'https://example.com/chat/1',
    );
    expect(
      screen.getAllByRole('button', { name: /通\s*过/ }).length,
    ).toBeGreaterThan(0);
  });

  it('renders today sync-check handoff with authorized project and action', async () => {
    mocks.getProjects.mockResolvedValue({
      records: [{ id: 5, name: '全渠道云' }],
      total: 1,
    });
    mocks.listAiRuns.mockResolvedValue([
      {
        id: 91,
        kind: 'SYNC_CHECK',
        sopCode: 'fact-sync',
        sopVersion: 1,
        projectId: 5,
        ownerUserId: 7,
        bizDate: '2026-09-02',
        triggerSource: 'AUTOLOOP',
        status: 'SUCCEEDED',
        epoch: 1,
        attempt: 0,
        summary: JSON.stringify({
          state: 'NEED_INPUT',
          message: '待补项目可共享的资料',
        }),
      },
    ]);

    render(<WorkbenchPage />);

    expect(await screen.findByText('今日交接')).toBeInTheDocument();
    expect(await screen.findByText('全渠道云')).toBeInTheDocument();
    expect(
      screen.getAllByText('待补项目可共享的资料').length,
    ).toBeGreaterThan(0);
    expect(
      screen.getByRole('button', { name: /去补资料/ }),
    ).toBeInTheDocument();
    expect(mocks.listAiRuns).toHaveBeenCalledWith({
      kind: 'SYNC_CHECK',
      bizDate: expect.any(String),
    });
  });

  it('refreshes sync-check handoff without stale cross-visit data', async () => {
    mocks.listAiRuns.mockResolvedValueOnce([]).mockResolvedValueOnce([
      {
        id: 92,
        kind: 'SYNC_CHECK',
        sopCode: 'fact-sync',
        sopVersion: 1,
        projectId: 5,
        ownerUserId: 7,
        bizDate: '2026-09-02',
        triggerSource: 'AUTOLOOP',
        status: 'SUCCEEDED',
        epoch: 1,
        attempt: 0,
        summary: JSON.stringify({ state: 'READY', message: '资料可用' }),
      },
    ]);

    render(<WorkbenchPage />);
    expect(
      await screen.findByText('今日暂无新晨报与下班交接'),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '刷新工作台' }));

    expect((await screen.findAllByText('资料可用')).length).toBeGreaterThan(0);
    expect(mocks.listAiRuns).toHaveBeenCalledTimes(2);
  });

  it('shows pending/running as in-progress and never fakes success without summary', async () => {
    mocks.getProjects.mockResolvedValue({
      records: [
        { id: 5, name: '待检查项目' },
        { id: 6, name: '检查中项目' },
        { id: 7, name: '无摘要项目' },
      ],
      total: 3,
    });
    const base = {
      kind: 'SYNC_CHECK',
      sopCode: 'fact-sync',
      sopVersion: 1,
      ownerUserId: 7,
      bizDate: '2026-09-02',
      triggerSource: 'AUTOLOOP',
      epoch: 1,
      attempt: 0,
    };
    mocks.listAiRuns.mockResolvedValue([
      { ...base, id: 93, projectId: 5, status: 'PENDING', summary: null },
      { ...base, id: 94, projectId: 6, status: 'RUNNING', summary: null },
      { ...base, id: 95, projectId: 7, status: 'SUCCEEDED', summary: null },
    ]);

    render(<WorkbenchPage />);

    expect(await screen.findByText('待检查')).toBeInTheDocument();
    expect(screen.getByText('正在检查')).toBeInTheDocument();
    expect(screen.getByText('检查完成，结果待确认')).toBeInTheDocument();
    expect(screen.queryByText('资料可用')).toBeNull();
    expect(screen.queryByText('同步检查失败，请稍后重试')).toBeNull();
  });

  it('prioritizes RUNNING over stale retryable summary, but PENDING+retryable stays retryable', async () => {
    mocks.getProjects.mockResolvedValue({
      records: [
        { id: 5, name: '重试中项目' },
        { id: 6, name: '待重试项目' },
      ],
      total: 2,
    });
    const base = {
      kind: 'SYNC_CHECK',
      sopCode: 'fact-sync',
      sopVersion: 1,
      ownerUserId: 7,
      bizDate: '2026-09-02',
      triggerSource: 'AUTOLOOP',
      epoch: 1,
      attempt: 0,
      summary: JSON.stringify({
        state: 'RETRYABLE',
        message: '同步检查失败，可稍后重试',
      }),
    };
    mocks.listAiRuns.mockResolvedValue([
      { ...base, id: 96, projectId: 5, status: 'RUNNING' },
      { ...base, id: 97, projectId: 6, status: 'PENDING' },
    ]);

    render(<WorkbenchPage />);

    expect(await screen.findByText('正在检查')).toBeInTheDocument();
    expect(screen.getByText('同步检查失败，可重试')).toBeInTheDocument();
    expect(screen.queryByText('同步检查失败，请稍后重试')).toBeNull();
  });

  it('keeps sync-check empty and error states isolated from the rest of workbench', async () => {
    const { unmount } = render(<WorkbenchPage />);
    expect(
      await screen.findByText('今日暂无新晨报与下班交接'),
    ).toBeInTheDocument();
    unmount();

    mocks.listAiRuns.mockRejectedValueOnce(new Error('401'));
    render(<WorkbenchPage />);
    expect(await screen.findByText('交接结果没加载出来')).toBeInTheDocument();
  });

  it('renders approved artifacts with an apply button, hides the group when empty', async () => {
    mocks.getMyReviews.mockImplementation((status?: string) =>
      Promise.resolve(
        status === 'APPROVED'
          ? [
              {
                id: 41,
                kind: 'PLAN',
                title: '回款口径对齐方案',
                status: 'APPROVED',
              },
            ]
          : [],
      ),
    );

    const { unmount } = render(<WorkbenchPage />);

    expect(await screen.findByText('回款口径对齐方案')).toBeInTheDocument();
    const applyButtons = screen.getAllByRole('button', { name: /采\s*纳/ });
    expect(applyButtons.length).toBeGreaterThan(0);
    fireEvent.click(applyButtons[0]);
    await waitFor(() => expect(mocks.applyArtifact).toHaveBeenCalledWith(41));

    unmount();

    mocks.getMyReviews.mockResolvedValue([]);
    render(<WorkbenchPage />);
    expect(await screen.findByText('待你拍板')).toBeInTheDocument();
    expect(screen.queryByText(/已通过待采纳/)).toBeNull();
  });

  it('renders pending gates in decision card, counts in headerSummary, navigates with focus, and approves via batchConfirmations', async () => {
    mocks.getMyConfirmations.mockResolvedValue({
      queue: {
        gates: [
          {
            type: 'GATE',
            id: 301,
            runId: 888,
            title: '方案闸门',
            detail: '请审批技术方案「云端编码试点」',
            risk: 'HIGH',
            expectedAttempt: 1,
            expectedRework: 0,
          },
        ],
        artifacts: [],
      },
      lowRiskCount: 0,
    });

    render(<WorkbenchPage />);

    const gateLink = await screen.findByText('请审批技术方案「云端编码试点」');
    expect(gateLink).toBeInTheDocument();
    expect(screen.getByText(/有 1 项待拍板/)).toBeInTheDocument();

    fireEvent.click(gateLink);
    expect(navigateMock).toHaveBeenCalledWith('/ai-runs?focus=888');

    const approveBtn = screen.getByRole('button', { name: /通\s*过/ });
    fireEvent.click(approveBtn);

    await waitFor(() =>
      expect(mocks.batchConfirmations).toHaveBeenCalledWith({
        gates: [{ id: 301, expectedAttempt: 1, expectedRework: 0 }],
        approve: true,
        reason: undefined,
      }),
    );
  });

  it('shows warning alert when getMyConfirmations fails instead of silently showing empty', async () => {
    mocks.getMyConfirmations.mockRejectedValueOnce(new Error('500'));
    render(<WorkbenchPage />);
    expect(
      await screen.findByText(/待拍板闸门暂时拉取不到/),
    ).toBeInTheDocument();
  });

  it('shows reviewError warning even when pendingGates is non-empty', async () => {
    mocks.getMyConfirmations.mockResolvedValueOnce({
      queue: {
        gates: [
          {
            type: 'GATE',
            id: 302,
            runId: 889,
            title: '方案闸门',
            detail: '请审批技术方案「对称告警测试」',
            risk: 'HIGH',
            expectedAttempt: 1,
            expectedRework: 0,
          },
        ],
        artifacts: [],
      },
      lowRiskCount: 0,
    });
    mocks.getMyReviews.mockImplementation((status?: string) =>
      status === 'IN_REVIEW' ? Promise.reject(new Error('500')) : Promise.resolve([]),
    );

    render(<WorkbenchPage />);

    expect(
      await screen.findByText('请审批技术方案「对称告警测试」'),
    ).toBeInTheDocument();
    expect(
      await screen.findByText(/评审队列暂时拉取不到/),
    ).toBeInTheDocument();
  });
});
