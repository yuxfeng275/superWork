import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider, message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SystemRolesPage from './index';

const mocks = vi.hoisted(() => ({
  getRoles: vi.fn(),
  getMenus: vi.fn(),
  getPermissions: vi.fn(),
  getBusinessLines: vi.fn(),
  getProjects: vi.fn(),
  getRoleAuthorization: vi.fn(),
  assignRoleAuthorization: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: mocks }));

const roleA = { id: 1, name: '合成角色甲', code: 'EXAMPLE_A', status: 1 };
const roleB = { id: 2, name: '合成角色乙', code: 'EXAMPLE_B', status: 1 };
const accessA = { menuIds: [31], permissionIds: [11], dataScope: 'ALL' };
const accessB = { menuIds: [32], permissionIds: [12], dataScope: 'SELF' };

beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
  mocks.getRoles.mockResolvedValue([roleA, roleB]);
  mocks.getMenus.mockResolvedValue([{ id: 31, name: '菜单甲' }, { id: 32, name: '菜单乙' }]);
  mocks.getPermissions.mockResolvedValue([
    { id: 11, name: '权限甲', code: 'synthetic:a' }, { id: 12, name: '权限乙', code: 'synthetic:b' },
  ]);
  mocks.getBusinessLines.mockResolvedValue({ records: [] });
  mocks.getProjects.mockResolvedValue({ records: [] });
  mocks.assignRoleAuthorization.mockResolvedValue(undefined);
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

async function openPage() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><SystemRolesPage /></ConfigProvider>);
  const a = (await screen.findByText('合成角色甲')).closest('.sw-role-row') as HTMLElement;
  const b = screen.getByText('合成角色乙').closest('.sw-role-row') as HTMLElement;
  return {
    a: within(a).getByRole('button', { name: /配置授权/ }),
    b: within(b).getByRole('button', { name: /配置授权/ }),
  };
}

describe('当前角色授权快照', () => {
  it('乙角色加载失败时无甲的旧配置，待重试完成后才可保存乙角色', async () => {
    mocks.getRoleAuthorization.mockResolvedValueOnce(accessA)
      .mockRejectedValueOnce(new Error('synthetic denied')).mockResolvedValueOnce(accessB);
    const { a, b } = await openPage();
    fireEvent.click(a);
    let dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色甲/ });
    expect(await within(dialog).findByRole('checkbox', { name: /权限甲/ })).toBeChecked();
    fireEvent.click(b);
    dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色乙/ });
    expect(await within(dialog).findByText('无法读取当前角色的授权')).toBeVisible();
    expect(within(dialog).queryByRole('checkbox', { name: /权限甲/ })).not.toBeInTheDocument();
    expect(within(dialog).getByRole('button', { name: '保存授权' })).toBeDisabled();
    fireEvent.click(within(dialog).getByRole('button', { name: '保存授权' }));
    fireEvent.keyDown(dialog, { key: 'Enter' });
    expect(mocks.assignRoleAuthorization).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '重试读取授权' }));
    expect(await within(dialog).findByRole('checkbox', { name: /权限乙/ })).toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: /权限甲/ })).not.toBeChecked();
    fireEvent.click(within(dialog).getByRole('button', { name: '保存授权' }));
    await waitFor(() => expect(mocks.assignRoleAuthorization)
      .toHaveBeenCalledExactlyOnceWith(2, [32], [12], 'SELF', ''));
  });

  it('旧角色的快速切换和迟到响应不能改当前角色配置', async () => {
    let release!: (value: typeof accessA) => void;
    mocks.getRoleAuthorization.mockReturnValueOnce(new Promise((resolve) => { release = resolve; }))
      .mockResolvedValueOnce(accessB);
    const { a, b } = await openPage();
    fireEvent.click(a);
    fireEvent.click(b);
    const dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色乙/ });
    expect(await within(dialog).findByRole('checkbox', { name: /权限乙/ })).toBeChecked();

    await act(async () => release(accessA));

    expect(within(dialog).getByRole('checkbox', { name: /权限乙/ })).toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: /权限甲/ })).not.toBeChecked();
    fireEvent.click(within(dialog).getByRole('button', { name: '保存授权' }));
    await waitFor(() => expect(mocks.assignRoleAuthorization)
      .toHaveBeenCalledExactlyOnceWith(2, [32], [12], 'SELF', ''));
  });

  it('非完整授权响应不会按空权限保存', async () => {
    mocks.getRoleAuthorization.mockResolvedValueOnce({ menuIds: [31], dataScope: 'SELF' });
    const { a } = await openPage();
    fireEvent.click(a);
    const dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色甲/ });
    expect(await within(dialog).findByText('本角色的授权配置不完整')).toBeVisible();
    expect(within(dialog).getByRole('button', { name: '保存授权' })).toBeDisabled();
    expect(mocks.assignRoleAuthorization).not.toHaveBeenCalled();
  });

  it('已从后台删除的旧列表角色显示重试且授权写入为零', async () => {
    mocks.getRoleAuthorization.mockRejectedValueOnce(new Error('角色不存在'));
    const { b } = await openPage();
    fireEvent.click(b);
    const dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色乙/ });
    expect(await within(dialog).findByText('角色不存在')).toBeVisible();
    expect(within(dialog).getByRole('button', { name: '保存授权' })).toBeDisabled();
    expect(mocks.assignRoleAuthorization).not.toHaveBeenCalled();
  });

  it('历史 DEPT 可维护权限且原部门范围按原值提交', async () => {
    mocks.getRoleAuthorization.mockResolvedValueOnce({
      ...accessA, dataScope: 'DEPT', dataScopeValue: '12,18',
    });
    const { a } = await openPage();
    fireEvent.click(a);
    const dialog = await screen.findByRole('dialog', { name: /配置授权.*合成角色甲/ });
    expect(await within(dialog).findByText('按部门（历史范围）')).toBeVisible();
    fireEvent.click(within(dialog).getByRole('checkbox', { name: /权限乙/ }));
    fireEvent.click(within(dialog).getByRole('button', { name: '保存授权' }));
    await waitFor(() => expect(mocks.assignRoleAuthorization)
      .toHaveBeenCalledExactlyOnceWith(1, [31], [11, 12], 'DEPT', '12,18'));
  });

});
