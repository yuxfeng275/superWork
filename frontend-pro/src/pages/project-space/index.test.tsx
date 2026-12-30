import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type {
  ContextPreviewResult,
  FactPageResult,
  ProjectSpaceItem,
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
  canManageRepos: false,
  factCount: 120,
  factCount7d: 14,
  fileCount: 6,
  repoCount: 1,
  artifactInReviewCount: 2,
  activeRunCount: 1,
};

const projectB: ProjectSpaceItem = {
  ...projectA,
  id: 2,
  name: '客户交付项目',
  code: 'CS-02',
  factCount: 35,
  factCount7d: 3,
  fileCount: 2,
  artifactInReviewCount: 0,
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
  summary: 'AI 可读取 1 条共享事实、1 份共享文件；已拦截 3 条受限事实与 1 份受限文件',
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
  mocks.listGitRepos.mockResolvedValue([]);
  mocks.updateFactVisibility.mockResolvedValue({
    ...factsPage.list[0],
    visibility: 'OWNER',
    effectiveVisibility: 'OWNER',
  });
});

afterEach(cleanup);

describe('独立项目空间（/project-space）', () => {
  it('普通成员 canWrite=true 显示补充事实/文件入口，且支持切换项目同步 URL', async () => {
    render(<ProjectSpacePage />);

    expect(
      await screen.findByRole('heading', { name: '合拍主仓' }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole('button', { name: /补充事实\/文件/ }),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /客户交付项目/ }));
    await waitFor(() => {
      expect(mocks.historyReplace).toHaveBeenCalledWith('/project-space/2');
    });
    expect(
      await screen.findByRole('heading', { name: '客户交付项目' }),
    ).toBeInTheDocument();
  });

  it('全类型事实筛选、关键词搜索与点击打开详情抽屉', async () => {
    render(<ProjectSpacePage />);
    await screen.findByRole('heading', { name: '合拍主仓' });

    fireEvent.click(screen.getByRole('tab', { name: '项目事实' }));
    expect(await screen.findByText('架构评审邮件同步')).toBeInTheDocument();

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

  it('打开 AI 可见上下文脱敏预览弹窗展示共享事实、文件与拦截计数', async () => {
    render(<ProjectSpacePage />);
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
