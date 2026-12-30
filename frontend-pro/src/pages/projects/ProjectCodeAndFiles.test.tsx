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
        repoUrl: 'https://github.com/bu/superWork.git',
        defaultBranch: 'master',
        agent: 'pi-runner',
        testCommand: 'npm test',
        enabled: 1,
      },
    ]);
    apiMocks.createCodeTaskRun.mockResolvedValue({
      id: 901,
      runNo: 'CT-20261230-001',
    });

    render(<ProjectGitRepoSection projectId={11} canManage />);

    expect(await screen.findByText(/平台：GitHub/)).toBeInTheDocument();
    expect(screen.getByText(/验证：npm test/)).toBeInTheDocument();
    expect(screen.getByText(/执行器 Pi 沙箱/)).toBeInTheDocument();

    const bindBtn = screen.getByRole('button', { name: /绑定仓库/ });
    fireEvent.click(bindBtn);
    expect(await screen.findByLabelText('验证命令（可选）')).toBeInTheDocument();
    expect(
      screen.queryByText('LoopForge 云端沙箱映射（可选）'),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText(/自动复用合拍『模型管理』默认模型及云效配置/),
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));

    const launchBtn = screen.getByRole('button', { name: /发起 AI 编码/ });
    await waitFor(() => expect(launchBtn).not.toBeDisabled());
    fireEvent.click(launchBtn);
    expect(await screen.findByText('发起 AI 编码（Pi 沙箱）')).toBeInTheDocument();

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
