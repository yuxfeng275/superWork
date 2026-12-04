import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { SystemConfigGroup } from '@/services/superwork/api';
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
  const promise = new Promise<T>((done) => { resolve = done; });
  return { promise, resolve };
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
});
