import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type {
  ContextPreviewResult,
  FactPageResult,
  ProjectSpaceItem,
  SpaceGitRepoItem,
  SpaceOverviewResult,
} from '@/services/superwork/projectSpaceApi';
import ProjectSpacePage from './index';

const mocks = vi.hoisted(() => ({
  listProjects: vi.fn(),
  getOverview: vi.fn(),
  listFacts: vi.fn(),
  updateFactVisibility: vi.fn(),
  getContextPreview: vi.fn(),
  syncProject: vi.fn(),
  addNoteFact: vi.fn(),
  uploadFactFile: vi.fn(),
  listFiles: vi.fn(),
  uploadSpaceFile: vi.fn(),
  downloadFile: vi.fn(),
  listGitRepos: vi.fn(),
  saveGitRepo: vi.fn(),
  deleteGitRepo: vi.fn(),
  historyReplace: vi.fn(),
  historyPush: vi.fn(),
}));

vi.mock('@umijs/max', () => ({
  useParams: () => ({}),
  history: {
    replace: mocks.historyReplace,
    push: mocks.historyPush,
  },
}));

vi.mock('@/services/superwork/projectSpaceApi', async (importOriginal) => ({
  ...(await importOriginal<
    typeof import('@/services/superwork/projectSpaceApi')
  >()),
  projectSpaceApi: mocks,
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

const projectA: ProjectSpaceItem = {
  id: 1,
  name: '合拍主仓',
  code: 'SW-01',
  status: 1,
  managerId: 9,
  managerName: '张经理',
  description: '研发/合拍主仓',
  canRead: true,
  canWrite: true,
  isProjectManager: false,
  canManageRepos: true,
  factCount: 120,
  factCount7d: 14,
  fileCount: 6,
  repoCount: 1,
  artifactInReviewCount: 24,
  activeRunCount: 3,
};

const projectB: ProjectSpaceItem = {
  ...projectA,
  id: 2,
  name: '客户交付项目',
  code: 'CS-02',
  canWrite: false,
  canManageRepos: false,
  factCount: 35,
  factCount7d: 3,
  fileCount: 2,
  artifactInReviewCount: 0,
  activeRunCount: 0,
};

const makeOverview = (project: ProjectSpaceItem): SpaceOverviewResult => ({
  project,
  members: [
    {
      id: 1,
      projectId: project.id,
      userId: 10,
      username: 'member1',
      realName: '普通成员',
      role: '研发',
    },
  ],
  summary: {
    bySource: { EMAIL: 80, KEY_MATTER: 25, WORKITEM: 15 },
    total: project.factCount,
    lowQuality: 1,
    last24h: 4,
    ungrouped: 0,
    ungroupedFiles: 0,
    isolated: null,
    thisWeekZero: false,
    truncated: false,
  },
  recentRuns: [],
  pendingArtifacts: [],
  latestFacts: [],
});

const factsPage: FactPageResult = {
  list: [
    {
      id: 501,
      projectId: 1,
      sourceType: 'EMAIL',
      sourceRef: 'email:1001',
      actorId: 10,
      title: '架构评审邮件同步',
      digest: '确认采用独立项目空间',
      body: '详细正文：确认采用独立项目空间方案',
      visibility: 'PROJECT',
      effectiveVisibility: 'PROJECT',
      happenedAt: '2026-12-30T10:00:00',
    },
  ],
  total: 1,
  page: 1,
  pageSize: 20,
};

const previewData: ContextPreviewResult = {
  maxChars: 24000,
  usedChars: 1280,
  includedFacts: [
    {
      id: 501,
      sourceType: 'EMAIL',
      title: '架构评审邮件同步',
      bodyPreview: '确认采用独立项目空间',
      occurredAt: '2026-12-30T10:00:00',
    },
  ],
  includedFiles: [
    {
      id: 301,
      fileName: '架构设计.md',
      fileSize: 2048,
      mimeType: 'text/markdown',
    },
  ],
  blockedFactCount: 3,
  blockedFileCount: 1,
  summary:
    'AI 可读取 1 条共享事实、1 份共享文件；已拦截 3 条受限事实与 1 份受限文件',
};

const repoWithPiRunner: SpaceGitRepoItem = {
  id: 88,
  projectId: 1,
  name: 'superWork',
  repoUrl: 'https://github.com/bu/superwork.git',
  defaultBranch: 'master',
  workDir: '',
  agent: 'pi-runner',
  credentialRef: 'github:sw',
  testCommand: 'npm test',
  enabled: 1,
};

beforeEach(() => {
  vi.resetAllMocks();
  mocks.listProjects.mockResolvedValue([projectA, projectB]);
  mocks.getOverview.mockImplementation((pid: number) =>
    Promise.resolve(makeOverview(pid === 2 ? projectB : projectA)),
  );
  mocks.listFacts.mockResolvedValue(factsPage);
  mocks.getContextPreview.mockResolvedValue(previewData);
  mocks.listFiles.mockResolvedValue([]);
  mocks.listGitRepos.mockResolvedValue([repoWithPiRunner]);
  mocks.saveGitRepo.mockResolvedValue(repoWithPiRunner);
  mocks.updateFactVisibility.mockResolvedValue({
    ...factsPage.list[0],
    visibility: 'OWNER',
    effectiveVisibility: 'OWNER',
  });
});

afterEach(cleanup);

describe('独立项目空间（/project-space）', () => {
  it('普通成员 canWrite=true 显示补充与上传入口；只读项目 canWrite=false 隐藏写入口并展示真实聚合 KPI', async () => {
    render(<ProjectSpacePage currentUserId={10} />);

    expect(
      await screen.findByRole('heading', { name: '合拍主仓' }),
    ).toBeInTheDocument();
    expect(await screen.findByText('24')).toBeInTheDocument();
    expect(screen.getByText('3')).toBeInTheDocument();
    expect(
      screen.getByRole('button', { name: /补充事实\/文件/ }),
    ).toBeInTheDocument();

    // 文件库 Tab 在 canWrite=true 时显示上传按钮
    fireEvent.click(screen.getByRole('tab', { name: '文件库' }));
    expect(
      await screen.findByRole('button', { name: /上传文件/ }),
    ).toBeInTheDocument();

    // 切换到 canWrite=false 的项目 B，写入口全部隐藏
    fireEvent.click(screen.getByRole('button', { name: /客户交付项目/ }));
    await waitFor(() => {
      expect(mocks.historyReplace).toHaveBeenCalledWith('/project-space/2');
    });
    expect(
      await screen.findByRole('heading', { name: '客户交付项目' }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: /补充事实\/文件/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: /上传文件/ }),
    ).not.toBeInTheDocument();
  });

  it('全类型事实筛选、关键词搜索、详情抽屉可见性修改与 composeSignal 消费清零不重复弹窗', async () => {
    render(<ProjectSpacePage currentUserId={10} />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    // 点击顶部「补充事实/文件」弹出一次弹窗，切到其他 Tab 再切回「项目事实」不再自动弹出
    fireEvent.click(screen.getByRole('button', { name: /补充事实\/文件/ }));
    expect(
      await screen.findByText('补充项目事实或上传文件'),
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole('tab', { name: '空间总览' }));
    await waitFor(() => {
      expect(
        screen.queryByText('补充项目事实或上传文件'),
      ).not.toBeInTheDocument();
    });
    fireEvent.click(screen.getByRole('tab', { name: '项目事实' }));
    expect(await screen.findByText('架构评审邮件同步')).toBeInTheDocument();
    expect(
      screen.queryByText('补充项目事实或上传文件'),
    ).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '邮件同步' }));
    await waitFor(() => {
      expect(mocks.listFacts).toHaveBeenCalledWith(
        1,
        expect.objectContaining({ types: 'EMAIL', page: 1 }),
        expect.any(AbortSignal),
      );
    });

    fireEvent.change(screen.getByLabelText('搜索项目事实'), {
      target: { value: '架构' },
    });
    await waitFor(() => {
      expect(mocks.listFacts).toHaveBeenCalledWith(
        1,
        expect.objectContaining({ q: '架构' }),
        expect.any(AbortSignal),
      );
    });

    fireEvent.click(screen.getByText('架构评审邮件同步'));
    expect(
      await screen.findByText('详细正文：确认采用独立项目空间方案'),
    ).toBeInTheDocument();

    const visSelect = screen.getByRole('combobox', { name: '修改事实可见性' });
    fireEvent.mouseDown(visSelect);
    const ownerOption = await screen.findByText('仅自己可见（AI 拦截）');
    fireEvent.click(ownerOption);
    await waitFor(() => {
      expect(mocks.updateFactVisibility).toHaveBeenCalledWith(1, 501, 'OWNER');
    });
  });

  it('新建代码仓默认 Pi 沙箱，填写 testCommand 并 trim 后传给 saveGitRepo，且不展示 LoopForge 3 输入框', async () => {
    render(<ProjectSpacePage currentUserId={10} />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    fireEvent.click(screen.getByRole('tab', { name: '代码仓' }));
    expect(await screen.findByText('superWork')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /绑定代码仓/ }));
    expect(await screen.findByLabelText('HTTPS 仓库地址')).toBeInTheDocument();

    expect(
      screen.queryByText('LoopForge 云端沙箱映射（可选）'),
    ).not.toBeInTheDocument();
    expect(screen.queryByLabelText('LoopForge 项目 ID')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('LoopForge 仓库 ID')).not.toBeInTheDocument();
    expect(
      screen.queryByLabelText('LoopForge 工作流 ID'),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText(/自动复用合拍『模型管理』默认模型及云效配置/),
    ).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText('显示名称'), {
      target: { value: '新建前端仓' },
    });
    fireEvent.change(screen.getByLabelText('HTTPS 仓库地址'), {
      target: { value: 'https://codeup.aliyun.com/bu/web-app.git' },
    });
    fireEvent.change(screen.getByLabelText('验证命令（可选）'), {
      target: { value: '  npm run test  ' },
    });

    fireEvent.click(screen.getByRole('button', { name: '保 存' }));
    await waitFor(() => {
      expect(mocks.saveGitRepo).toHaveBeenCalledWith(
        1,
        expect.objectContaining({
          id: undefined,
          name: '新建前端仓',
          repoUrl: 'https://codeup.aliyun.com/bu/web-app.git',
          agent: 'pi-runner',
          testCommand: 'npm run test',
        }),
      );
    });
    const savedPayload = mocks.saveGitRepo.mock.calls[0][1];
    expect(savedPayload).not.toHaveProperty('loopforgeProjectId');
    expect(savedPayload).not.toHaveProperty('loopforgeRepositoryId');
    expect(savedPayload).not.toHaveProperty('loopforgeWorkflowId');
  });

  it('编辑已有代码仓时回填 testCommand 并支持修改与清空转 null', async () => {
    render(<ProjectSpacePage currentUserId={10} />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    fireEvent.click(screen.getByRole('tab', { name: '代码仓' }));
    expect(await screen.findByText('superWork')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '编 辑' }));
    expect(await screen.findByText('编辑代码仓')).toBeInTheDocument();

    const testCmdInput = screen.getByLabelText('验证命令（可选）');
    expect(testCmdInput).toHaveValue('npm test');

    fireEvent.change(testCmdInput, {
      target: { value: '  pnpm test  ' },
    });
    fireEvent.click(screen.getByRole('button', { name: '保 存' }));
    await waitFor(() => {
      expect(mocks.saveGitRepo).toHaveBeenCalledWith(
        1,
        expect.objectContaining({
          id: 88,
          testCommand: 'pnpm test',
        }),
      );
    });

    fireEvent.click(screen.getByRole('button', { name: '编 辑' }));
    fireEvent.change(await screen.findByLabelText('验证命令（可选）'), {
      target: { value: '   ' },
    });
    fireEvent.click(screen.getByRole('button', { name: '保 存' }));
    await waitFor(() => {
      expect(mocks.saveGitRepo).toHaveBeenLastCalledWith(
        1,
        expect.objectContaining({
          id: 88,
          testCommand: null,
        }),
      );
    });
  });

  it('代码仓页签自动识别 GitHub / 云效 / 通用 Git 平台并展示验证命令与历史执行器兼容标签', async () => {
    const codeupRepo: SpaceGitRepoItem = {
      ...repoWithPiRunner,
      id: 89,
      name: 'docsRepo',
      repoUrl: 'https://codeup.aliyun.com/org/docs.git',
      agent: 'loopforge',
      testCommand: null,
    };
    const genericRepo: SpaceGitRepoItem = {
      ...repoWithPiRunner,
      id: 90,
      name: 'selfHosted',
      repoUrl: 'https://git.example.com/org/tool.git',
      agent: 'dsh',
      testCommand: 'pytest',
    };
    mocks.listGitRepos.mockResolvedValue([
      repoWithPiRunner,
      codeupRepo,
      genericRepo,
    ]);

    render(<ProjectSpacePage currentUserId={10} />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    fireEvent.click(screen.getByRole('tab', { name: '代码仓' }));
    expect(await screen.findByText('superWork')).toBeInTheDocument();
    expect(screen.getByText('平台：GitHub')).toBeInTheDocument();
    expect(screen.getByText('平台：云效')).toBeInTheDocument();
    expect(screen.getByText('平台：通用 Git')).toBeInTheDocument();
    expect(screen.getByText('执行器：Pi 沙箱')).toBeInTheDocument();
    expect(screen.getByText('执行器：历史沙箱 (LoopForge)')).toBeInTheDocument();
    expect(screen.getByText('验证：npm test')).toBeInTheDocument();
    expect(screen.getByText('验证：pytest')).toBeInTheDocument();
    expect(screen.queryByText(/LoopForge：/)).not.toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: /前往 AI 运行发起代码任务/ }),
    ).not.toBeInTheDocument();

    const repoCard = screen
      .getByRole('heading', { name: /已绑定代码仓/ })
      .closest('div')?.parentElement;
    expect(repoCard).toBeTruthy();

    fireEvent.click(
      within(repoCard as HTMLElement).getByRole('button', {
        name: /发起交付事项/,
      }),
    );
    expect(mocks.historyPush).toHaveBeenCalledWith(
      '/delivery?projectId=1&new=1',
    );

    fireEvent.click(
      within(repoCard as HTMLElement).getByRole('button', {
        name: /运行记录/,
      }),
    );
    expect(mocks.historyPush).toHaveBeenCalledWith('/ai-runs');
  });

  it('切项目竞态守卫：晚返回的项目 A 总览不能覆盖项目 B', async () => {
    const slowOverviewA = deferred<SpaceOverviewResult>();
    mocks.getOverview
      .mockReturnValueOnce(slowOverviewA.promise)
      .mockResolvedValueOnce(makeOverview(projectB));

    render(<ProjectSpacePage currentUserId={10} />);
    expect(
      await screen.findByRole('heading', { name: '合拍主仓' }),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /客户交付项目/ }));
    expect(
      await screen.findByRole('heading', { name: '客户交付项目' }),
    ).toBeInTheDocument();

    await act(async () => {
      slowOverviewA.resolve(makeOverview(projectA));
    });

    expect(
      screen.getByRole('heading', { name: '客户交付项目' }),
    ).toBeInTheDocument();
  });

  it('打开 AI 可见上下文脱敏预览弹窗展示共享事实、文件与拦截计数', async () => {
    render(<ProjectSpacePage currentUserId={10} />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    fireEvent.click(screen.getByRole('button', { name: /AI 可见上下文预览/ }));

    expect(
      await screen.findByText(/已按隐私红线拦截 3 条受限事实、1 份受限文件/),
    ).toBeInTheDocument();
    expect(screen.getByText('[fact:501]')).toBeInTheDocument();
    expect(screen.getByText('[file:301]')).toBeInTheDocument();
    expect(screen.getByText('架构设计.md')).toBeInTheDocument();
  });
});
