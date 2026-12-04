import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError, type SystemConfigGroup } from '@/services/superwork/api';
import SystemConfigsPage from './index';

const api = vi.hoisted(() => ({
  getSystemConfigGroups: vi.fn(), getSystemConfigGroup: vi.fn(), saveSystemConfigGroup: vi.fn(),
}));
vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: api,
}));
vi.mock('@umijs/max', () => ({
  useModel: () => ({ initialState: { currentUser: { role: 'admin' } } }),
}));

const catalog = [
  { groupCode: 'example-A', groupName: '合成配置甲', configuredCount: 1, itemCount: 1 },
  { groupCode: 'example-B', groupName: '合成配置乙', configuredCount: 1, itemCount: 1 },
];
const group = (code: string, value: string): SystemConfigGroup => ({
  groupCode: code,
  groupName: code === 'example-A' ? '合成配置甲' : '合成配置乙',
  items: [{ key: 'setting', name: '合成参数', value, valueType: 'STRING', configured: true,
    required: true, sensitive: false, sortOrder: 1 }],
});
const a = group('example-A', '甲原值');
const b = group('example-B', '乙原值');
const switchToB = () => fireEvent.click(screen.getByRole('button', { name: /合成配置乙/ }));

function deferred<T>() {
  let resolve!: (result: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((done, fail) => { resolve = done; reject = fail; });
  return { promise, resolve, reject };
}

beforeEach(() => {
  vi.resetAllMocks();
  api.getSystemConfigGroups.mockResolvedValue(catalog);
  api.getSystemConfigGroup.mockImplementation(async (code: string) => code === 'example-A' ? a : b);
  api.saveSystemConfigGroup.mockResolvedValue(b);
});
afterEach(cleanup);

describe('配置详情读取与草稿按当前分组独立', () => {
  it('初次读甲慢，乙失败不能保存成甲，重试成功只提交乙的编辑', async () => {
    const slow = deferred<SystemConfigGroup>();
    api.getSystemConfigGroup.mockReturnValueOnce(slow.promise)
      .mockRejectedValueOnce(new Error('synthetic unavailable')).mockResolvedValueOnce(b);
    render(<SystemConfigsPage />);
    await screen.findByRole('button', { name: /合成配置乙/ });
    await waitFor(() => expect(api.getSystemConfigGroup).toHaveBeenCalledExactlyOnceWith('example-A'));
    switchToB();
    expect(await screen.findByText('当前配置组读取失败')).toBeVisible();
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled();

    await act(async () => slow.resolve(a));
    expect(screen.queryByRole('textbox', { name: '合成参数' })).not.toBeInTheDocument();
    expect(api.getSystemConfigGroups).toHaveBeenCalledTimes(1);
    expect(api.getSystemConfigGroup.mock.calls).toEqual([['example-A'], ['example-B']]);
    fireEvent.click(screen.getByRole('button', { name: '重试读取配置组' }));
    const field = await screen.findByRole('textbox', { name: '合成参数' });
    expect(field).toHaveValue('乙原值');
    fireEvent.change(field, { target: { value: '乙新写的参数' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    await waitFor(() => expect(api.saveSystemConfigGroup)
      .toHaveBeenCalledExactlyOnceWith('example-B', { setting: '乙新写的参数' }));
  });

  it('同一组后台读取和较早保存回执都不覆盖之后输入的草稿', async () => {
    const refresh = deferred<SystemConfigGroup>();
    const save = deferred<SystemConfigGroup>();
    api.getSystemConfigGroup.mockResolvedValueOnce(a)
      .mockResolvedValueOnce(b).mockReturnValueOnce(refresh.promise);
    api.saveSystemConfigGroup.mockReturnValueOnce(save.promise);
    render(<SystemConfigsPage />);
    const first = await screen.findByRole('textbox', { name: '合成参数' });
    expect(first).toHaveValue('甲原值');
    switchToB();
    const field = await screen.findByDisplayValue('乙原值');
    fireEvent.click(screen.getByRole('button', { name: '刷新配置' }));
    fireEvent.change(field, { target: { value: '正在读详情时写下的内容' } });
    await act(async () => refresh.resolve(group('example-B', '后台读到的内容')));
    expect(field).toHaveValue('正在读详情时写下的内容');
    expect(api.getSystemConfigGroup.mock.calls).toEqual([['example-A'], ['example-B'], ['example-B']]);

    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    expect(api.saveSystemConfigGroup).toHaveBeenCalledExactlyOnceWith('example-B', { setting: '正在读详情时写下的内容' });
    fireEvent.change(field, { target: { value: '保存尚在进行时继续写' } });
    await act(async () => save.resolve(group('example-B', '正在读详情时写下的内容')));
    expect(field).toHaveValue('保存尚在进行时继续写');
    expect(screen.getByRole('button', { name: '保存配置' })).toBeEnabled();
  });

  it('旧 GET 晚于保存回执返回时不会把已确认的新值改回旧值', async () => {
    const older = deferred<SystemConfigGroup>();
    api.getSystemConfigGroup.mockResolvedValueOnce(a).mockReturnValueOnce(older.promise);
    api.saveSystemConfigGroup.mockResolvedValueOnce(group('example-A', '已确认的新值'));
    render(<SystemConfigsPage />);
    const field = await screen.findByRole('textbox', { name: '合成参数' });
    fireEvent.click(screen.getByRole('button', { name: '刷新配置' }));
    await waitFor(() => expect(api.getSystemConfigGroup).toHaveBeenCalledTimes(2));
    fireEvent.change(field, { target: { value: '已确认的新值' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    await waitFor(() => expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled());

    await act(async () => older.resolve(a));

    expect(field).toHaveValue('已确认的新值');
    expect(api.saveSystemConfigGroup).toHaveBeenCalledExactlyOnceWith('example-A', { setting: '已确认的新值' });
  });

  it('同组读取明确拒绝后，迟到的保存回执不能恢复配置内容', async () => {
    const read = deferred<SystemConfigGroup>();
    const save = deferred<SystemConfigGroup>();
    api.getSystemConfigGroup.mockResolvedValueOnce(a).mockReturnValueOnce(read.promise);
    api.saveSystemConfigGroup.mockReturnValueOnce(save.promise);
    render(<SystemConfigsPage />);
    const field = await screen.findByRole('textbox', { name: '合成参数' });
    fireEvent.change(field, { target: { value: '提交时曾有权限' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    fireEvent.click(screen.getByRole('button', { name: '刷新配置' }));
    await act(async () => read.reject(new ApiRequestError('synthetic denied', 200, 403)));
    expect(await screen.findByText('当前配置组读取失败')).toBeVisible();
    expect(screen.queryByRole('textbox', { name: '合成参数' })).not.toBeInTheDocument();

    await act(async () => save.resolve(group('example-A', '迟到回执里的配置内容')));

    expect(screen.queryByRole('textbox', { name: '合成参数' })).not.toBeInTheDocument();
    expect(screen.queryByDisplayValue('迟到回执里的配置内容')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '保存配置' })).toBeDisabled();
    expect(api.getSystemConfigGroup).toHaveBeenCalledTimes(2);
  });


  it('目录先拒绝后，晚到的保存和详情读取都不会还原配置或保存入口', async () => {
    const catalogRefresh = deferred<typeof catalog>();
    const groupRefresh = deferred<SystemConfigGroup>();
    const save = deferred<SystemConfigGroup>();
    api.getSystemConfigGroups.mockResolvedValueOnce(catalog).mockReturnValueOnce(catalogRefresh.promise);
    api.getSystemConfigGroup.mockResolvedValueOnce(a).mockReturnValueOnce(groupRefresh.promise);
    api.saveSystemConfigGroup.mockReturnValueOnce(save.promise);
    render(<SystemConfigsPage />);
    const field = await screen.findByRole('textbox', { name: '合成参数' });
    fireEvent.change(field, { target: { value: '撤权前提交' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    fireEvent.change(field, { target: { value: '撤权前的新草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '刷新配置' }));
    await waitFor(() => expect(api.getSystemConfigGroup).toHaveBeenCalledTimes(2));
    await act(async () => catalogRefresh.reject(new ApiRequestError('synthetic catalog denied', 403)));

    expect(await screen.findByText('配置分组列表读取失败')).toBeVisible();
    expect(screen.queryByRole('textbox', { name: '合成参数' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '保存配置' })).not.toBeInTheDocument();
    await act(async () => save.resolve(group('example-A', '旧 PUT 回执')));
    await act(async () => groupRefresh.resolve(group('example-A', '旧 GET 详情')));
    expect(screen.queryByDisplayValue(/旧 PUT|旧 GET|撤权前的新草稿/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /合成配置甲/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '保存配置' })).not.toBeInTheDocument();
    expect(api.getSystemConfigGroups).toHaveBeenCalledTimes(2);
  });

  it('只有写权限不足时保留读取得到的配置和输入', async () => {
    api.saveSystemConfigGroup.mockRejectedValueOnce(new ApiRequestError('synthetic write denied', 403));
    render(<SystemConfigsPage />);
    const field = await screen.findByRole('textbox', { name: '合成参数' });
    fireEvent.change(field, { target: { value: '要保留的草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));

    await waitFor(() => expect(screen.getByRole('button', { name: '保存配置' })).toBeEnabled());
    expect(field).toHaveValue('要保留的草稿');
    expect(screen.getByRole('button', { name: /合成配置甲/ })).toBeVisible();
  });

});
