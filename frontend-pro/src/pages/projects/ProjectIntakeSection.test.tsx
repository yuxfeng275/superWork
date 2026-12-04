import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider, message } from 'antd';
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

const renderIntakeWithoutMotion = () => render(
  <ConfigProvider theme={{ token: { motion: false } }}>
    <ProjectIntakeSection projectId={11} />
  </ConfigProvider>,
);

describe('ProjectIntakeSection 投递凭证', () => {
  let successSpy: ReturnType<typeof vi.spyOn>;
  let errorSpy: ReturnType<typeof vi.spyOn>;
  let warningSpy: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    vi.resetAllMocks();
    successSpy = vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
    errorSpy = vi.spyOn(message, 'error').mockImplementation(() => undefined as never);
    warningSpy = vi.spyOn(message, 'warning').mockImplementation(() => undefined as never);
    mocks.listProjectFacts.mockResolvedValue([]);
    mocks.getProjectFactsSummary.mockResolvedValue({ bySource: {}, total: 0 });
    mocks.getProjectTree.mockResolvedValue([]);
  });

  afterEach(() => {
    successSpy.mockRestore();
    errorSpy.mockRestore();
    warningSpy.mockRestore();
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
      expect.stringContaining('说明已保存：事实 #42（仅本公司）'),
    );
  });

  it('POST 失败保留表单并允许正常重试，不进入待核对', async () => {
    const posted = fact({ id: 42, sourceType: 'NOTE' });
    mocks.addProjectFactNote.mockRejectedValueOnce(new Error('保存失败'));
    mocks.getProjectFact.mockResolvedValue(posted);

    render(<ProjectIntakeSection projectId={11} />);
    fireEvent.click(screen.getByText('写说明'));
    const titleInput = screen.getByPlaceholderText(
      '例如：客户砍价到 8 折，还没最终点头',
    ) as HTMLInputElement;
    fireEvent.change(titleInput, { target: { value: '交接说明' } });
    fireEvent.change(
      screen.getByPlaceholderText('把没写在合同里的约定、口头承诺、风险都写下来'),
      { target: { value: '明早先看这份' } },
    );
    fireEvent.click(screen.getByRole('button', { name: '记进事实' }));

    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('保存失败'));
    expect(titleInput.value).toBe('交接说明');
    expect(screen.queryByText('待核对凭证')).toBeNull();
    expect(mocks.getProjectFact).not.toHaveBeenCalled();

    mocks.addProjectFactNote.mockResolvedValueOnce(posted);
    await waitFor(() =>
      expect(screen.getByRole('button', { name: /记进事实/ })).toBeEnabled(),
    );
    fireEvent.click(screen.getByRole('button', { name: /记进事实/ }));
    await waitFor(() =>
      expect(successSpy).toHaveBeenCalledWith(
        expect.stringContaining('说明已保存：事实 #42'),
      ),
    );
    expect(mocks.addProjectFactNote).toHaveBeenCalledTimes(2);
  });

  it('POST 成功读回失败时保留待核对凭证，重试只 GET 同一 ID', async () => {
    const posted = fact({ id: 42, sourceType: 'NOTE' });
    mocks.addProjectFactNote.mockResolvedValue(posted);
    mocks.getProjectFact
      .mockRejectedValueOnce(new Error('请求的资源不存在'))
      .mockResolvedValue(posted);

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

    await screen.findByText('待核对凭证');
    expect(
      (screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头') as HTMLInputElement)
        .value,
    ).toBe('');
    expect(mocks.addProjectFactNote).toHaveBeenCalledTimes(1);
    expect(successSpy).not.toHaveBeenCalled();
    expect(errorSpy).not.toHaveBeenCalled();
    expect(warningSpy).toHaveBeenCalledWith(
      expect.stringContaining('说明已提交，暂时无法核对凭证'),
    );

    fireEvent.click(screen.getByRole('button', { name: '重新核对' }));
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledTimes(2));
    await waitFor(() =>
      expect(successSpy).toHaveBeenCalledWith(
        expect.stringContaining('说明已保存：事实 #42'),
      ),
    );
    expect(mocks.addProjectFactNote).toHaveBeenCalledTimes(1);
    expect(screen.queryByText('待核对凭证')).toBeNull();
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

  it('多文件部分回查失败时各自独立：一个待核对，另一个正常成功', async () => {
    const a = fileFact(2, 'file:2');
    const b = fileFact(3, 'file:3');
    let failA = true;
    mocks.uploadProjectFactFile.mockImplementation(
      (_projectId: number, payload: { file: File }) =>
        Promise.resolve(payload.file.name === 'a.md' ? a : b),
    );
    mocks.getProjectFact.mockImplementation((_projectId: number, factId: number) =>
      factId === 2 && failA
        ? Promise.reject(new Error('回查暂时不可用'))
        : Promise.resolve(factId === 2 ? a : b),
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

    await screen.findByText('待核对凭证');
    await waitFor(() =>
      expect(successSpy).toHaveBeenCalledWith(
        expect.stringContaining('档案 #3'),
      ),
    );
    expect(screen.queryByText('档案 #2')).not.toBeNull();
    failA = false;
    fireEvent.click(screen.getByRole('button', { name: '重新核对' }));
    await waitFor(() =>
      expect(successSpy).toHaveBeenCalledWith(
        expect.stringContaining('档案 #2'),
      ),
    );
    expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(2);
  });

  it('旧文件批次完成只移除自己的文件，慢上传后新增备注与失败文件继续保留', async () => {
    let finishFirst!: (value: ProjectFact) => void;
    let failSecond!: (reason: Error) => void;
    mocks.uploadProjectFactFile
      .mockReturnValueOnce(new Promise<ProjectFact>((resolve) => { finishFirst = resolve; }))
      .mockReturnValueOnce(new Promise<ProjectFact>((_resolve, reject) => { failSecond = reject; }));
    mocks.getProjectFact.mockResolvedValue(fileFact(41, 'file:41'));
    renderIntakeWithoutMotion();
    const note = screen.getByPlaceholderText('例如：客户 9/1 口头确认的价格，以这份报价为准');
    const choose = (name: string) => fireEvent.change(
      document.querySelector('input[type="file"]') as HTMLInputElement, {
        target: { files: [new File([name], name, { type: 'text/markdown' })] },
      },
    );

    fireEvent.change(note, { target: { value: '第一次选择时的备注' } });
    choose('第一次.md');
    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(1));
    fireEvent.change(note, { target: { value: '本次新写的备注' } });
    choose('新选择.md');
    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(2));

    await act(async () => finishFirst(fileFact(41, 'file:41')));
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 41));
    await waitFor(() => expect(screen.queryByText('第一次.md')).not.toBeInTheDocument());
    expect(screen.getByText('新选择.md')).toBeVisible();
    expect(note).toHaveValue('本次新写的备注');

    await act(async () => failSecond(new Error('合成上传失败')));
    expect(errorSpy).toHaveBeenCalledWith('合成上传失败');
    expect(screen.getByText('新选择.md')).toBeVisible();
    expect(note).toHaveValue('本次新写的备注');
    expect(mocks.uploadProjectFactFile.mock.calls.map(([, payload]) => payload.note))
      .toEqual(['第一次选择时的备注', '本次新写的备注']);
  });

  it('同一批有未成功文件时保留该批备注，不被先成功的文件清除', async () => {
    const first = fileFact(42, 'file:42');
    mocks.uploadProjectFactFile
      .mockResolvedValueOnce(first)
      .mockRejectedValueOnce(new Error('合成部分失败'));
    mocks.getProjectFact.mockResolvedValue(first);
    renderIntakeWithoutMotion();
    const note = screen.getByPlaceholderText('例如：客户 9/1 口头确认的价格，以这份报价为准');
    fireEvent.change(note, { target: { value: '给两个文件的批次备注' } });
    fireEvent.change(document.querySelector('input[type="file"]') as HTMLInputElement, {
      target: { files: [new File(['a'], '甲.md'), new File(['b'], '乙.md')] },
    });

    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('合成部分失败'));
    await waitFor(() => expect(screen.queryByText('甲.md')).not.toBeInTheDocument());
    expect(screen.getByText('乙.md')).toBeVisible();
    expect(note).toHaveValue('给两个文件的批次备注');
    expect(mocks.uploadProjectFactFile.mock.calls.map(([, payload]) => payload.note))
      .toEqual(['给两个文件的批次备注', '给两个文件的批次备注']);
  });

  it('前批失败、后批成功时，同一版本的备注仍留给失败文件，上传中无移除按钮', async () => {
    let failFirst!: (reason: Error) => void;
    let finishSecond!: (fact: ProjectFact) => void;
    mocks.uploadProjectFactFile
      .mockReturnValueOnce(new Promise<ProjectFact>((_resolve, reject) => { failFirst = reject; }))
      .mockReturnValueOnce(new Promise<ProjectFact>((resolve) => { finishSecond = resolve; }));
    mocks.getProjectFact.mockResolvedValue(fileFact(31, 'file:31'));
    renderIntakeWithoutMotion();
    const note = screen.getByPlaceholderText('例如：客户 9/1 口头确认的价格，以这份报价为准');
    const choose = (name: string) => fireEvent.change(
      document.querySelector('input[type="file"]') as HTMLInputElement,
      { target: { files: [new File([name], name)] } },
    );

    fireEvent.change(note, { target: { value: '前后两批共用的备注' } });
    choose('失败批次.md');
    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(1));
    expect(screen.getByText('失败批次.md')).toBeVisible();
    expect(screen.queryByRole('button', { name: '移出列表（不撤回投递）' })).not.toBeInTheDocument();

    choose('后续成功批次.md');
    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(2));
    await act(async () => failFirst(new Error('合成前批失败')));
    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('合成前批失败'));
    await act(async () => finishSecond(fileFact(31, 'file:31')));
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 31));
    await waitFor(() => expect(screen.queryByText('后续成功批次.md')).not.toBeInTheDocument());
    expect(screen.getByText('失败批次.md')).toBeVisible();
    expect(note).toHaveValue('前后两批共用的备注');
    expect(mocks.uploadProjectFactFile.mock.calls.map(([, payload]) => payload.note))
      .toEqual(['前后两批共用的备注', '前后两批共用的备注']);
  });

  it('仅修改可见性也保留新草稿，旧文件成功后下一份仍带原备注和新范围', async () => {
    let finishFirst!: (value: ProjectFact) => void;
    const a = fileFact(61, 'file:61');
    const b = fileFact(62, 'file:62');
    mocks.uploadProjectFactFile.mockReturnValueOnce(
      new Promise<ProjectFact>((resolve) => { finishFirst = resolve; }),
    ).mockResolvedValueOnce(b);
    mocks.getProjectFact.mockImplementation((_projectId: number, id: number) =>
      Promise.resolve(id === 61 ? a : b));
    renderIntakeWithoutMotion();
    const note = screen.getByPlaceholderText('例如：客户 9/1 口头确认的价格，以这份报价为准');
    const choose = (name: string) => fireEvent.change(
      document.querySelector('input[type="file"]') as HTMLInputElement,
      { target: { files: [new File([name], name)] } },
    );
    fireEvent.change(note, { target: { value: '给下一份文件的备注' } });
    choose('初始范围.md');
    await waitFor(() => expect(mocks.uploadProjectFactFile).toHaveBeenCalledTimes(1));
    const scope = screen.getByRole('combobox');
    fireEvent.mouseDown(scope);
    fireEvent.click(await screen.findByText('仅本公司', { selector: '.ant-select-item-option-content' }));
    await act(async () => finishFirst(a));
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 61));
    expect(note).toHaveValue('给下一份文件的备注');

    choose('新范围.md');
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 62));
    expect(mocks.uploadProjectFactFile.mock.calls[1][1]).toMatchObject({
      note: '给下一份文件的备注', visibility: 'PRIVATE_COMPANY',
    });
    await waitFor(() => expect(note).toHaveValue(''));
  });

  it('移出具体失败项保留备注，显式重选并成功后可以清空相同版本备注', async () => {
    const saved = fileFact(66, 'file:66');
    mocks.uploadProjectFactFile.mockRejectedValueOnce(new Error('合成失败')).mockResolvedValueOnce(saved);
    mocks.getProjectFact.mockResolvedValue(saved);
    renderIntakeWithoutMotion();
    const note = screen.getByPlaceholderText('例如：客户 9/1 口头确认的价格，以这份报价为准');
    const choose = () => fireEvent.change(
      document.querySelector('input[type="file"]') as HTMLInputElement,
      { target: { files: [new File(['a'], '需要重选.md')] } },
    );
    fireEvent.change(note, { target: { value: '重选时也要发送的备注' } });
    choose();
    await waitFor(() => expect(errorSpy).toHaveBeenCalledWith('合成失败'));
    fireEvent.click(await screen.findByRole('button', { name: '移出列表（不撤回投递）' }));
    await waitFor(() => expect(screen.queryByText('需要重选.md')).not.toBeInTheDocument());
    expect(note).toHaveValue('重选时也要发送的备注');

    choose();
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 66));
    expect(mocks.uploadProjectFactFile.mock.calls[1][1].note).toBe('重选时也要发送的备注');
    await waitFor(() => expect(note).toHaveValue(''));
  });

  it('说明请求只提交冻结内容，编辑后即使还原标题也保留当前整份草稿', async () => {
    let finish!: (value: ProjectFact) => void;
    const replied = fact({ id: 43, sourceType: 'NOTE' });
    mocks.addProjectFactNote.mockReturnValue(new Promise<ProjectFact>((resolve) => { finish = resolve; }));
    mocks.getProjectFact.mockResolvedValue(replied);
    render(<ProjectIntakeSection projectId={11} />);
    fireEvent.click(screen.getByText('写说明'));
    const title = screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头');
    const body = screen.getByPlaceholderText('把没写在合同里的约定、口头承诺、风险都写下来');
    fireEvent.change(title, { target: { value: '原说明' } });
    fireEvent.change(body, { target: { value: '原正文' } });
    fireEvent.click(screen.getByRole('button', { name: '记进事实' }));
    fireEvent.change(title, { target: { value: '临时标题' } });
    fireEvent.change(title, { target: { value: '原说明' } });
    fireEvent.change(body, { target: { value: '新正文' } });

    await act(async () => finish(replied));
    await waitFor(() => expect(mocks.getProjectFact).toHaveBeenCalledWith(11, 43));
    expect(mocks.addProjectFactNote).toHaveBeenCalledWith(11, {
      title: '原说明', body: '原正文', visibility: undefined,
    });
    expect(title).toHaveValue('原说明');
    expect(body).toHaveValue('新正文');
  });

  it('跨项目晚到的 POST ACK 不写入新项目表单或待核对凭证', async () => {
    let resolvePost: (value: ProjectFact) => void = () => {};
    const posted = fact({ id: 42, sourceType: 'NOTE' });
    mocks.addProjectFactNote.mockReturnValue(
      new Promise<ProjectFact>((resolve) => {
        resolvePost = resolve;
      }),
    );

    const view = render(<ProjectIntakeSection projectId={11} />);
    fireEvent.click(screen.getByText('写说明'));
    fireEvent.change(
      screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头'),
      { target: { value: '旧项目说明' } },
    );
    fireEvent.change(
      screen.getByPlaceholderText('把没写在合同里的约定、口头承诺、风险都写下来'),
      { target: { value: '旧项目正文' } },
    );
    fireEvent.click(screen.getByRole('button', { name: '记进事实' }));

    view.rerender(<ProjectIntakeSection projectId={12} />);
    resolvePost(posted);

    await waitFor(() =>
      expect(
        (screen.getByPlaceholderText('例如：客户砍价到 8 折，还没最终点头') as HTMLInputElement)
          .value,
      ).toBe(''),
    );
    await waitFor(() => expect(mocks.getProjectFact).not.toHaveBeenCalled());
    expect(screen.queryByText('待核对凭证')).toBeNull();
    expect(successSpy).not.toHaveBeenCalled();
    expect(warningSpy).not.toHaveBeenCalled();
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
