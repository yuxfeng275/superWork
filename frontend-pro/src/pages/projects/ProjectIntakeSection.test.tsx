import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ProjectFact } from '@/services/superwork/api';

const mocks = vi.hoisted(() => ({
  listProjectFacts: vi.fn(),
  getProjectFactsSummary: vi.fn(),
  getProjectFact: vi.fn(),
  uploadProjectFactFile: vi.fn(),
  addProjectFactNote: vi.fn(),
  ingestProjectChat: vi.fn(),
  getProjectTree: vi.fn(),
  downloadProjectFile: vi.fn(),
}));

vi.mock('@/services/superwork/api', () => ({
  superworkApi: mocks,
}));

import ProjectIntakeSection from './ProjectIntakeSection';

const fact = (overrides: Partial<ProjectFact>): ProjectFact => ({
  id: 1,
  projectId: 11,
  sourceType: 'NOTE',
  title: '说明',
  visibility: 'PROJECT',
  ...overrides,
});

const fileFact = (id: number, sourceRef: string): ProjectFact =>
  fact({
    id,
    sourceType: 'FILE_UPLOAD',
    sourceRef,
    title: `文件${id}.md`,
    visibility: 'PRIVATE_COMPANY',
    fileId: Number(/^file:(\d+)$/.exec(sourceRef)?.[1] ?? 0) || undefined,
  });

describe('ProjectIntakeSection 投递凭证', () => {
  let successSpy: ReturnType<typeof vi.spyOn>;
  let errorSpy: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    vi.clearAllMocks();
    successSpy = vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
    errorSpy = vi.spyOn(message, 'error').mockImplementation(() => undefined as never);
    mocks.listProjectFacts.mockResolvedValue([]);
    mocks.getProjectFactsSummary.mockResolvedValue({ bySource: {}, total: 0 });
    mocks.getProjectTree.mockResolvedValue([]);
  });

  afterEach(() => {
    successSpy.mockRestore();
    errorSpy.mockRestore();
  });

  it('说明按事实 ID 独立回查并显示真实可见范围', async () => {
    const persisted = fact({ id: 42, sourceType: 'NOTE', visibility: 'PRIVATE_COMPANY' });
    mocks.addProjectFactNote.mockResolvedValue(persisted);
    mocks.getProjectFact.mockResolvedValue(persisted);

    render(<ProjectIntakeSection projectId={11} />);
    fireEvent.click(screen.getByText('写说明'));
    fireEvent.change(
      screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头'),
      { target: { value: '交接说明' } },
    );
    fireEvent.change(
      screen.getByPlaceholderText('把没写在合同里的约定、口头承诺、风险都写下来'),
      { target: { value: '明早先看这份' } },
    );
    fireEvent.click(screen.getByRole('button', { name: '记进事实' }));

    await waitFor(() =>
      expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 42),
    );
    expect(successSpy).toHaveBeenCalledWith(
      expect.stringContaining('说明已落库：事实 #42（仅本公司）'),
    );
  });

  it('回执按 ID 读不到时不报成功，并显示可见错误', async () => {
    const posted = fact({ id: 42, sourceType: 'NOTE' });
    mocks.addProjectFactNote.mockResolvedValue(posted);
    mocks.getProjectFact.mockRejectedValue(new Error('请求的资源不存在'));

    render(<ProjectIntakeSection projectId={11} />);
    fireEvent.click(screen.getByText('写说明'));
    fireEvent.change(
      screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头'),
      { target: { value: '交接说明' } },
    );
    fireEvent.change(
      screen.getByPlaceholderText('把没写在合同里的约定、口头承诺、风险都写下来'),
      { target: { value: '明早先看这份' } },
    );
    fireEvent.click(screen.getByRole('button', { name: '记进事实' }));

    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 42));
    expect(successSpy).not.toHaveBeenCalled();
    expect(errorSpy).toHaveBeenCalledWith(expect.stringContaining('请求的资源不存在'));
  });

  it('最近投递显示档案/事实凭证并可走受授权下载入口', async () => {
    const listed = {
      ...fileFact(2, 'file:2'),
      visibility: 'PROJECT' as const,
      effectiveVisibility: 'OWNER' as const,
    };
    mocks.listProjectFacts.mockResolvedValue([listed]);

    render(<ProjectIntakeSection projectId={11} />);

    await screen.findByText('档案 #2');
    expect(screen.getByText('事实 #2')).toBeInTheDocument();
    expect(screen.getByText('仅自己可见')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '下载原文' }));
    await waitFor(() =>
      expect(mocks.downloadProjectFile).toHaveBeenCalledWith(2, '文件2.md'),
    );
  });

  it('多文件并发时各自按档案/事实 ID 核对，不因列表请求序号互相覆盖', async () => {
    const a = fileFact(2, 'file:2');
    const b = fileFact(3, 'file:3');
    mocks.uploadProjectFactFile.mockImplementation(
      (_projectId: number, payload: { file: File }) =>
        Promise.resolve(payload.file.name === 'a.md' ? a : b),
    );
    mocks.getProjectFact.mockImplementation((_projectId: number, factId: number) =>
      Promise.resolve(factId === 2 ? a : b),
    );
    mocks.listProjectFacts.mockResolvedValue([a, b]);

    render(<ProjectIntakeSection projectId={11} />);
    const input = document.querySelector('input[type="file"]') as HTMLInputElement;
    fireEvent.change(input, {
      target: {
        files: [
          new File(['a'], 'a.md', { type: 'text/markdown' }),
          new File(['b'], 'b.md', { type: 'text/markdown' }),
        ],
      },
    });

    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(2));
    await waitFor(() => {
      expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 2);
      expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 3);
    });
    const receiptTexts = successSpy.mock.calls.map((call: unknown[]) =>
      String(call[0]),
    );
    expect(receiptTexts.some((text: string) => text.includes('档案 #2'))).toBe(true);
    expect(receiptTexts.some((text: string) => text.includes('档案 #3'))).toBe(true);
  });

  it('快速切项目时旧项目响应不覆盖新项目，读取失败显示可见错误', async () => {
    let resolveOld: (rows: ProjectFact[]) => void = () => {};
    const oldRows = new Promise<ProjectFact[]>((resolve) => {
      resolveOld = resolve;
    });
    const oldFact = fileFact(9, 'file:9');
    mocks.listProjectFacts.mockImplementation((projectId: number) =>
      projectId === 11 ? oldRows : Promise.reject(new Error('无权查看该项目文件')),
    );

    const view = render(<ProjectIntakeSection projectId={11} />);
    view.rerender(<ProjectIntakeSection projectId={12} />);
    resolveOld([oldFact]);

    await screen.findByText(/无权查看该项目文件/);
    await waitFor(() => expect(screen.queryByText('文件9.md')).toBeNull());
    expect(mocks.getProjectFact).not.toHaveBeenCalled();
  });
});
