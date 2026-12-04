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
  // rc-util 在 test 环境固定返回 test-id，真实页面为各控件生成独立的可访问 ID。
  vi.stubEnv('NODE_ENV', 'development');
  api.getTaskOverview.mockResolvedValue({ tasks: [a, b] });
  api.getRequirements.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [] });
  api.getProjectTree.mockResolvedValue([]);
  api.getBusinessLines.mockResolvedValue({ records: [] });
});
afterEach(() => {
  cleanup();
  vi.unstubAllEnvs();
});

function mount() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><TasksPage /></ConfigProvider>);
}

async function expandGroup(label = '合成项目') {
  const group = await screen.findByRole('button', { name: new RegExp(label) });
  if (group.getAttribute('aria-expanded') !== 'true') fireEvent.click(group);
}

async function taskDrawer(title: string) {
  // 校验实际标题和 aria-labelledby 关联，避免测试环境的 Space 文本计算影响抽屉定位。
  const label = await screen.findByText(title, { selector: '.ant-drawer-title .ant-space-item' });
  const heading = label.closest<HTMLElement>('.ant-drawer-title');
  if (!heading?.id) throw new Error('任务详情标题没有可访问的关联 ID');
  const dialog = await screen.findByRole('dialog', {
    name: (_computedName, element) => element?.getAttribute('aria-labelledby') === heading.id,
  });
  expect(heading).toHaveTextContent(title);
  expect(dialog).toContainElement(heading);
  await waitFor(() => expect(dialog).toBeVisible());
  return dialog;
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
    await expandGroup();
    fireEvent.click(await screen.findByText(a.title));
    const initial = await taskDrawer(a.title);
    close(initial);
    await act(async () => finish({ ...a, description: '已经关闭的旧详情' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    fireEvent.click(await screen.findByText(a.title));
    close(await taskDrawer(a.title));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    fireEvent.click(screen.getByText(b.title));
    const later = await taskDrawer(b.title);
    expect(await within(later).findByText('只属于 B 的新详情')).toBeVisible();
    await act(async () => finishSecond({ ...a, description: '不得盖过 B 的旧详情' }));
    expect(within(later).getByText('只属于 B 的新详情')).toBeVisible();
    expect(within(later).queryByText('不得盖过 B 的旧详情')).not.toBeInTheDocument();
  });

  it('B 读取失败保留 B 的标识和独立重试，未获得详情不可见状态操作', async () => {
    api.getTask.mockRejectedValueOnce(new Error('synthetic unavailable'))
      .mockResolvedValueOnce({ ...b, description: 'B 已恢复' });
    mount();
    await expandGroup();
    fireEvent.click(await screen.findByText(b.title));
    const dialog = await taskDrawer(b.title);
    expect(await within(dialog).findByText('任务详情暂时无法查看')).toBeVisible();
    expect(within(dialog).queryByRole('button', { name: '待开始' })).not.toBeInTheDocument();
    expect(api.updateTask).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '重试读取任务' }));
    expect(await within(dialog).findByText('B 已恢复')).toBeVisible();
    expect(api.getTask.mock.calls).toEqual([[12], [12]]);
  });

  it('项目 P 的状态回执不会把 P 的任务刷回已选中的项目 Q', async () => {
    api.getBusinessLines.mockResolvedValue({ records: [{ id: 3, name: '合成业务线' }] });
    api.getProjectTree.mockResolvedValue([{
      id: 21, name: '合成项目树', businessLineId: 3, children: [
        { id: 22, name: '合成项目 P', businessLineId: 3, children: [] },
        { id: 23, name: '合成项目 Q', businessLineId: 3, children: [] },
      ],
    }]);
    api.getTaskOverview.mockImplementation(async ({ projectId }) => ({
      tasks: projectId === 23 ? [{ ...b, projectName: '项目 Q 的任务组' }] : [{ ...a, projectName: '项目 P 的任务组' }],
    }));
    api.getTask.mockResolvedValue(a);
    let finish!: (result: unknown) => void;
    api.updateTask.mockReturnValueOnce(new Promise((resolve) => { finish = resolve; }));
    mount();
    await screen.findByRole('combobox', { name: '筛选任务项目' });
    const choose = async (name: string) => {
      fireEvent.mouseDown(screen.getByRole('combobox', { name: '筛选任务项目' }));
      fireEvent.click(await screen.findByText(name, { selector: '.ant-select-item-option-content' }));
    };
    await choose('合成项目 P');
    await waitFor(() => expect(api.getTaskOverview).toHaveBeenLastCalledWith(expect.objectContaining({ projectId: 22 })));
    await expandGroup('项目 P 的任务组');
    fireEvent.click(await screen.findByText(a.title));
    const drawer = await taskDrawer(a.title);
    fireEvent.click(await within(drawer).findByRole('button', { name: '开始处理' }));
    expect(api.updateTask).toHaveBeenCalledExactlyOnceWith(11, { status: '进行中' });
    close(drawer);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await choose('合成项目 Q');
    await expandGroup('项目 Q 的任务组');
    expect(await screen.findByText(b.title)).toBeVisible();
    await act(async () => finish({ ...a, status: '进行中' }));
    expect(screen.getByText(b.title)).toBeVisible();
    expect(screen.queryByText(a.title)).not.toBeInTheDocument();
    expect(api.getTaskOverview.mock.calls.map(([filters]) => filters.projectId)).toEqual([undefined, 22, 23]);
  });

});
