import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ReactNode } from 'react';
import TasksPage from './index';

const api = vi.hoisted(() => ({
  getTaskOverview: vi.fn(), getTask: vi.fn(), getRequirements: vi.fn(), getUsers: vi.fn(),
  getProjectTree: vi.fn(), getBusinessLines: vi.fn(), updateTask: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));
vi.mock('@umijs/max', () => ({
  Link: ({ to, children }: { to: string; children: ReactNode }) => <a href={to}>{children}</a>,
}));

const row = (id: number, title: string) => ({
  id, title, recordKey: `local:${id}`, dataSource: 'LOCAL', readOnly: false,
  status: '待开始', normalizedStatus: 'PENDING', projectName: '合成项目',
});
const a = row(11, '合成任务 A');
const b = row(12, '合成任务 B');

beforeEach(() => {
  vi.resetAllMocks();
  api.getTaskOverview.mockResolvedValue({ tasks: [a, b] });
  api.getRequirements.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [] });
  api.getProjectTree.mockResolvedValue([]);
  api.getBusinessLines.mockResolvedValue({ records: [] });
});
afterEach(cleanup);

function mount() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><TasksPage /></ConfigProvider>);
}

function close(dialog: HTMLElement) {
  fireEvent.keyDown(dialog, { key: 'Escape', keyCode: 27 });
}

describe('任务详情抽屉仅消费当前请求', () => {
  it('关闭后迟到响应不会重新打开，也不会盖过随后成功的另一任务', async () => {
    let finish!: (value: unknown) => void;
    let finishSecond!: (value: unknown) => void;
    api.getTask.mockReturnValueOnce(new Promise((resolve) => { finish = resolve; }))
      .mockReturnValueOnce(new Promise((resolve) => { finishSecond = resolve; }))
      .mockResolvedValueOnce({ ...b, description: '只属于 B 的新详情' });
    mount();
    fireEvent.click(await screen.findByText(a.title));
    const initial = await screen.findByRole('dialog', { name: a.title });
    close(initial);
    await act(async () => finish({ ...a, description: '已经关闭的旧详情' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    fireEvent.click(await screen.findByText(a.title));
    close(await screen.findByRole('dialog', { name: a.title }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    fireEvent.click(screen.getByText(b.title));
    const later = await screen.findByRole('dialog', { name: b.title });
    expect(await within(later).findByText('只属于 B 的新详情')).toBeVisible();
    await act(async () => finishSecond({ ...a, description: '不得盖过 B 的旧详情' }));
    expect(within(later).getByText('只属于 B 的新详情')).toBeVisible();
    expect(within(later).queryByText('不得盖过 B 的旧详情')).not.toBeInTheDocument();
  });

  it('B 读取失败保留 B 的标识和独立重试，未获得详情不可见状态操作', async () => {
    api.getTask.mockRejectedValueOnce(new Error('synthetic unavailable'))
      .mockResolvedValueOnce({ ...b, description: 'B 已恢复' });
    mount();
    fireEvent.click(await screen.findByText(b.title));
    const dialog = await screen.findByRole('dialog', { name: b.title });
    expect(await within(dialog).findByText('任务详情暂时无法查看')).toBeVisible();
    expect(within(dialog).queryByRole('button', { name: '待开始' })).not.toBeInTheDocument();
    expect(api.updateTask).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '重试读取任务' }));
    expect(await within(dialog).findByText('B 已恢复')).toBeVisible();
    expect(api.getTask.mock.calls).toEqual([[12], [12]]);
  });

  it('项目 P 的状态回执不会把 P 的任务刷回已选中的项目 Q', async () => {
    api.getProjectTree.mockResolvedValue([
      { id: 22, name: '合成项目 P', children: [] },
      { id: 23, name: '合成项目 Q', children: [] },
    ]);
    api.getTaskOverview.mockImplementation(async ({ projectId }) => ({ tasks: projectId === 23 ? [b] : [a] }));
    api.getTask.mockResolvedValue(a);
    let finish!: (result: unknown) => void;
    api.updateTask.mockReturnValueOnce(new Promise((resolve) => { finish = resolve; }));
    mount();
    await screen.findByText(a.title);
    const choose = async (name: string) => {
      fireEvent.mouseDown(screen.getByRole('combobox', { name: '筛选任务项目' }));
      fireEvent.click(await screen.findByText(name, { selector: '.ant-select-item-option-content' }));
    };
    await choose('合成项目 P');
    await waitFor(() => expect(api.getTaskOverview).toHaveBeenLastCalledWith(expect.objectContaining({ projectId: 22 })));
    fireEvent.click(await screen.findByText(a.title));
    const drawer = await screen.findByRole('dialog', { name: a.title });
    fireEvent.click(await within(drawer).findByRole('button', { name: '进行中' }));
    expect(api.updateTask).toHaveBeenCalledExactlyOnceWith(11, { status: '进行中' });
    close(drawer);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await choose('合成项目 Q');
    expect(await screen.findByText(b.title)).toBeVisible();
    await act(async () => finish({ ...a, status: '进行中' }));
    expect(screen.getByText(b.title)).toBeVisible();
    expect(screen.queryByText(a.title)).not.toBeInTheDocument();
    expect(api.getTaskOverview.mock.calls.map(([filters]) => filters.projectId)).toEqual([undefined, 22, 23]);
  });

});
