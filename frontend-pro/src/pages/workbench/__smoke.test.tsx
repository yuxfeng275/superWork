import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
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
  listAiRuns: vi.fn(),
  decideArtifact: vi.fn(),
  applyArtifact: vi.fn(),
    listProjectFacts: vi.fn(),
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
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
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
    listAiRuns: mocks.listAiRuns,
    decideArtifact: mocks.decideArtifact,
    applyArtifact: mocks.applyArtifact,
      listProjectFacts: mocks.listProjectFacts,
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
    mocks.listAiRuns.mockResolvedValue([]);
    mocks.decideArtifact.mockResolvedValue({ id: 1, status: 'APPROVED' });
    mocks.applyArtifact.mockResolvedValue({ id: 1, status: 'APPLIED' });
    mocks.listProjectFacts.mockResolvedValue([]);
  });

  it('renders cross-module kpis, queues and shortcuts from live functions', async () => {
    render(<WorkbenchPage />);

    expect(await screen.findByText('会员中心改版')).toBeInTheDocument();
    expect(
      Array.from(
        document.querySelectorAll('.sw-workbench-kpis .ant-statistic-title'),
      ).map((node) => node.textContent),
    ).toEqual([
      '进行中需求',
      '待上线',
      '进行中任务',
      '逾期任务',
      '风险大事儿',
      '跟进中商机',
    ]);

    expect(await screen.findByText('会员中心改版')).toBeInTheDocument();
    expect(screen.getByText('飞鹤周会事项')).toBeInTheDocument();
    expect(screen.getByText('飞鹤-SCRM系统采购')).toBeInTheDocument();
    expect(screen.getByText('待开始 4')).toBeInTheDocument();

    const shortcuts = screen.getByText('功能入口').closest('.ant-card');
    expect(shortcuts).toBeTruthy();
    const shortcutLinks = within(shortcuts as HTMLElement);
    expect(
      shortcutLinks.getByRole('link', { name: /需求管理/ }),
    ).toHaveAttribute('href', '/requirements');
    expect(shortcutLinks.getByRole('link', { name: /大事儿/ })).toHaveAttribute(
      'href',
      '/key-matters',
    );
    expect(
      shortcutLinks.getByRole('link', { name: /线索商机/ }),
    ).toHaveAttribute('href', '/opportunities');
    expect(
      shortcutLinks.getByRole('link', { name: /BU 驾驶舱/ }),
    ).toHaveAttribute('href', '/statistics');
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
    expect(quote).toHaveAttribute('href', '/quotations/88?focus=ready#approval');
    expect(quote).not.toHaveAttribute('target');
    expect(screen.getByRole('link', { name: '查看会议' })).toHaveAttribute('href', '/meetings/17');
    const external = screen.getByRole('link', { name: '打开外部资料（example.com）' });
    expect(external).toHaveAttribute('href', 'https://example.com/quotations/88');
    expect(external).toHaveAttribute('rel', 'noopener noreferrer');
    expect(screen.queryByText('https://example.com/quotations/88')).not.toBeInTheDocument();
    const list = quote.closest('ul');
    expect(list?.querySelectorAll('a')).toHaveLength(3);
    fireEvent.click(quote);
    expect(navigateMock).toHaveBeenCalledWith('/quotations/88?focus=ready#approval', {
      state: { briefReturn: expect.objectContaining({ sourceKey: 'workbench-source',
        itemKey: expect.stringMatching(/^1-\d+-1$/), actionKey: expect.stringMatching(/^\d+$/) }) },
    });
  });

  const savedBrief = (): AiBrief => ({
    id: 1,
    userId: 7,
    briefDate: '2026-09-01',
    content: JSON.stringify({ items: [{
      title: '先看这条晨报',
      why: '这是已读内容',
      links: ['/weekly-report?week=2026-08-31'],
    }] }),
  });

  it('后台刷新及临时失败都保留已有晨报节点、焦点和链接', async () => {
    let fail!: (reason: ApiRequestError) => void;
    const refresh = new Promise<AiBrief[]>((_resolve, reject) => { fail = reject; });
    mocks.getMyBriefs.mockResolvedValueOnce([savedBrief()]).mockReturnValueOnce(refresh);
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
    const brief = (items: unknown[]) => ({ ...savedBrief(), content: JSON.stringify({ items }) });
    mocks.getMyBriefs.mockResolvedValueOnce([brief([a, b])])
      .mockResolvedValueOnce([brief([c, a, b])])
      .mockResolvedValueOnce([brief([c, a])]);
    const { container } = render(<div className="ant-pro-layout-content"><WorkbenchPage /></div>);
    const scroll = container.firstElementChild as HTMLElement;
    const refresh = screen.getByRole('button', { name: '刷新晨报' });
    const second = await screen.findByRole('link', { name: '查看会议' });
    const entry = second.closest('li') as HTMLElement;
    vi.spyOn(entry, 'getBoundingClientRect').mockImplementation(() =>
      new DOMRect(0, screen.queryByText('新增在最前面') ? 140 : 100, 320, 42));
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
    await waitFor(() => expect(screen.queryByRole('link', { name: '查看会议' })).not.toBeInTheDocument());
    expect(refresh).toHaveFocus();
  });

  it('浏览器返回重新读取权限后，把焦点还给原晨报动作', async () => {
    mocks.getMyBriefs.mockResolvedValue([savedBrief()]);
    const previous = render(<WorkbenchPage />);
    const link = await screen.findByRole('link', { name: '查看周报' });
    fireEvent.click(link);
    previous.unmount();

    let approve!: (briefs: AiBrief[]) => void;
    mocks.getMyBriefs.mockReturnValueOnce(new Promise<AiBrief[]>((resolve) => { approve = resolve; }));
    const firstReturn = render(<WorkbenchPage />);
    expect(screen.queryByRole('link', { name: '查看周报' })).not.toBeInTheDocument();

    await act(async () => approve([savedBrief()]));
    const restored = await screen.findByRole('link', { name: '查看周报' });
    expect(restored).toHaveFocus();
    expect(sessionStorage.getItem('sw-morning-brief-return:workbench-source')).toBeTruthy();
    firstReturn.unmount();

    // 浏览器前进再次离开后返回，来源位置仍需以这次授权结果为准。
    render(<WorkbenchPage />);
    expect(await screen.findByRole('link', { name: '查看周报' })).toHaveFocus();
    expect(mocks.getMyBriefs).toHaveBeenCalledTimes(3);
  });

  it('返回时已无权限，不恢复原晨报正文及动作', async () => {
    mocks.getMyBriefs.mockResolvedValueOnce([savedBrief()])
      .mockRejectedValueOnce(new ApiRequestError('synthetic denied', 200, 404));
    const previous = render(<WorkbenchPage />);
    fireEvent.click(await screen.findByRole('link', { name: '查看周报' }));
    previous.unmount();

    render(<WorkbenchPage />);
    expect(await screen.findByText('晨报已不可查看。')).toBeVisible();
    expect(screen.queryByRole('link', { name: '查看周报' })).not.toBeInTheDocument();
  });

  it.each([[401, undefined], [403, undefined], [200, 403], [200, 404]])(
    '明确拒绝时移除旧晨报正文与链接（HTTP %s、业务码 %s）',
    async (status, code) => {
      mocks.getMyBriefs.mockResolvedValueOnce([savedBrief()])
        .mockRejectedValueOnce(new ApiRequestError('synthetic denied', status, code));
      render(<WorkbenchPage />);

      await screen.findByText('先看这条晨报');
      fireEvent.click(screen.getByRole('button', { name: '刷新晨报' }));
      await waitFor(() => expect(screen.getByText('晨报已不可查看。')).toBeVisible());
      expect(screen.queryByText('这是已读内容')).not.toBeInTheDocument();
      expect(screen.queryByRole('link', { name: '查看周报' })).not.toBeInTheDocument();
    },
  );

  it('renders pending artifact reviews with kind labels and decide buttons', async () => {
    // 同一个接口被按状态拉两次：IN_REVIEW（待评审）与 APPROVED（已通过待采纳）。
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
              { id: 32, kind: 'PATCH', title: '修复对账空值', status: 'IN_REVIEW' },
            ],
      ),
    );

    render(<WorkbenchPage />);

    expect(await screen.findByText('待我评审')).toBeInTheDocument();
    expect(await screen.findByText('会员中心改版方案')).toBeInTheDocument();
    expect(screen.getByText('方案')).toBeInTheDocument();
    expect(screen.getByText('补丁')).toBeInTheDocument();
    // antd Button 会在两个汉字之间插空格，故用正则匹配。
    expect(
      screen.getAllByRole('button', { name: /通\s*过/ }).length,
    ).toBeGreaterThan(0);
    expect(
      screen.getAllByRole('button', { name: /驳\s*回/ }).length,
    ).toBeGreaterThan(0);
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
                content: '第一段：口径统一到 T+1 出账。\n第二段：差异需人工复核。',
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
    // 抽屉底部依旧是可用的评审操作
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
    expect(screen.getAllByText('待补项目可共享的资料').length).toBeGreaterThan(0);
    expect(screen.getByRole('button', { name: /去补资料/ })).toBeInTheDocument();
    expect(mocks.listAiRuns).toHaveBeenCalledWith({
      kind: 'SYNC_CHECK',
      bizDate: expect.any(String),
    });
  });

  it('refreshes sync-check handoff without stale cross-visit data', async () => {
    mocks.listAiRuns
      .mockResolvedValueOnce([])
      .mockResolvedValueOnce([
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
    expect(await screen.findByText('今天还没有下班同步结果')).toBeInTheDocument();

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
    expect(await screen.findByText('今天还没有下班同步结果')).toBeInTheDocument();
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

    expect(
      await screen.findByText('回款口径对齐方案'),
    ).toBeInTheDocument();
    const applyButtons = screen.getAllByRole('button', { name: /采\s*纳/ });
    expect(applyButtons.length).toBeGreaterThan(0);

    unmount();

    // 没有已通过条目时整组不渲染
    mocks.getMyReviews.mockResolvedValue([]);
    render(<WorkbenchPage />);
    expect(await screen.findByText('待我评审')).toBeInTheDocument();
    expect(screen.queryByText(/已通过待采纳/)).toBeNull();
  });
});
