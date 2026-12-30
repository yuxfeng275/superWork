import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ProjectFilesSection from './ProjectFilesSection';
import ProjectGitRepoSection from './ProjectGitRepoSection';

const navigateMock = vi.fn();
vi.mock('@umijs/max', () => ({
  useNavigate: () => navigateMock,
}));

const apiMocks = vi.hoisted(() => ({
  listProjectFiles: vi.fn(),
  uploadProjectFile: vi.fn(),
  downloadProjectFile: vi.fn(),
  listProjectGitRepos: vi.fn(),
  saveProjectGitRepo: vi.fn(),
  deleteProjectGitRepo: vi.fn(),
  createCodeTaskRun: vi.fn(),
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/services/superwork/api')>()),
  superworkApi: apiMocks,
}));

describe('ProjectFilesSection & ProjectGitRepoSection AI 编码入口', () => {
  beforeEach(() => {
    vi.resetAllMocks();
  });

  afterEach(cleanup);

  it('ProjectFilesSection 列出文件、调用 downloadProjectFile，并在无写权限时隐藏上传按钮', async () => {
    apiMocks.listProjectFiles.mockResolvedValue([
      {
        id: 10,
        filename: 'spec.md',
        sizeBytes: 2048,
        source: 'UPLOAD',
        createdAt: '2026-12-30T10:00:00',
      },
    ]);
    apiMocks.downloadProjectFile.mockResolvedValue(undefined);

    render(<ProjectFilesSection projectId={11} canUpload={false} />);

    expect(await screen.findByText('spec.md')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /上传文件/ })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /下\s*载/ }));
    await waitFor(() =>
      expect(apiMocks.downloadProjectFile).toHaveBeenCalledWith(10, 'spec.md'),
    );
  });

  it('ProjectGitRepoSection 发起 AI 编码弹窗默认勾选方案过闸，提交后跳转到 /ai-runs?focus=<id>', async () => {
    apiMocks.listProjectGitRepos.mockResolvedValue([
      {
        id: 21,
        projectId: 11,
        name: 'superWork',
        repoUrl: 'https://git.example.com/bu/superWork.git',
        defaultBranch: 'master',
        agent: 'loopforge',
        enabled: 1,
      },
    ]);
    apiMocks.createCodeTaskRun.mockResolvedValue({
      id: 901,
      runNo: 'CT-20261230-001',
    });

    render(<ProjectGitRepoSection projectId={11} canManage />);

    const launchBtn = await screen.findByRole('button', { name: /发起 AI 编码/ });
    await waitFor(() => expect(launchBtn).not.toBeDisabled());
    fireEvent.click(launchBtn);

    fireEvent.change(await screen.findByPlaceholderText(/例如：列表页新增导出按钮/), {
      target: { value: '新增导出按钮' },
    });
    fireEvent.change(screen.getByPlaceholderText(/说明要改什么/), {
      target: { value: '在表格右上角增加 CSV 导出' },
    });
    fireEvent.click(screen.getByRole('button', { name: /发起任务/ }));

    await waitFor(() =>
      expect(apiMocks.createCodeTaskRun).toHaveBeenCalledWith({
        projectId: 11,
        repoId: 21,
        title: '新增导出按钮',
        goal: '在表格右上角增加 CSV 导出',
        skipPlanGate: false,
      }),
    );
    expect(navigateMock).toHaveBeenCalledWith('/ai-runs?focus=901');
  });
});
