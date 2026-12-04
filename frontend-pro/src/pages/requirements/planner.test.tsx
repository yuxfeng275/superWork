import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider, message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import RequirementsPage from './index';

const api = vi.hoisted(() => ({
  getRequirementOverview: vi.fn(), getRequirementById: vi.fn(), getProjects: vi.fn(),
  getUsers: vi.fn(), getBusinessLines: vi.fn(), getRequirementEvaluation: vi.fn(),
  getRequirementConfirmation: vi.fn(), getRequirementDelivery: vi.fn(), getRequirementTasks: vi.fn(),
  getDesignWorkLogs: vi.fn(), createDesignWorkLog: vi.fn(), updateDesignWorkLog: vi.fn(),
  deleteDesignWorkLog: vi.fn(),
}));
vi.mock('@umijs/max', () => ({
  useLocation: () => ({ pathname: '/requirements/19' }),
  history: { push: vi.fn() },
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

const original = [
  { id: 101, workType: '原型设计', estimatedHours: 5 },
  { id: 102, workType: 'UI设计', estimatedHours: 6 },
  { id: 103, workType: '技术方案设计', estimatedHours: 7 },
].map((row) => ({
  ...row, requirementId: 19, designerId: 8,
  plannedCompletedAt: '2026-12-12T13:00:00', updatedAt: '2026-12-05T00:00:00',
}));

beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
  api.getRequirementOverview.mockResolvedValue({ records: [], total: 0, current: 1, size: 20 });
  api.getRequirementById.mockResolvedValue({ id: 19, title: '合成设计需求', status: '待设计' });
  api.getProjects.mockResolvedValue({ records: [] });
  api.getBusinessLines.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [{ id: 8, realName: '设计测试账号' }] });
  api.getRequirementEvaluation.mockResolvedValue(null);
  api.getRequirementConfirmation.mockResolvedValue(null);
  api.getRequirementDelivery.mockResolvedValue(null);
  api.getRequirementTasks.mockResolvedValue([]);
  api.getDesignWorkLogs.mockResolvedValue(original);
  api.updateDesignWorkLog.mockResolvedValue({});
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

async function openPlanner() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><RequirementsPage /></ConfigProvider>);
  fireEvent.click(await screen.findByRole('button', { name: '设计规划' }));
  return screen.findByRole('dialog', { name: '配置设计规划' });
}

describe('设计规划保存必须基于当前需求的完整读取', () => {
  it('首次读取失败前没有可写配置，恢复后只修改一项，另外两项不写不删', async () => {
    api.getDesignWorkLogs.mockResolvedValueOnce(original)
      .mockRejectedValueOnce(new Error('synthetic unavailable'));
    const dialog = await openPlanner();
    expect(await within(dialog).findByText('设计规划暂时无法读取，请重试。')).toBeVisible();
    const save = within(dialog).getByRole('button', { name: '保存规划' });
    expect(save).toBeDisabled();
    expect(within(dialog).queryByRole('checkbox', { name: '原型设计' })).not.toBeInTheDocument();
    fireEvent.click(save);
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '重试读取规划' }));
    expect(await within(dialog).findByRole('checkbox', { name: '技术方案设计' })).toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: 'UI设计' })).toBeChecked();
    fireEvent.change(within(dialog).getByRole('spinbutton', { name: '原型设计工时' }), { target: { value: '10' } });
    fireEvent.click(save);

    await waitFor(() => expect(api.updateDesignWorkLog).toHaveBeenCalledExactlyOnceWith(101, { estimatedHours: 10 }));
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();
  });

  it('保存前再次读取失败时保留编辑，任何环节都不写入', async () => {
    api.getDesignWorkLogs.mockResolvedValueOnce(original).mockResolvedValueOnce(original)
      .mockRejectedValueOnce(new Error('synthetic pre-save failure'));
    const dialog = await openPlanner();
    const hours = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(hours, { target: { value: '10' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));

    expect(await within(dialog).findByText(/暂时无法核对或保存规划/)).toBeVisible();
    expect(hours).toHaveValue('10');
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));
    await waitFor(() => expect(api.updateDesignWorkLog).toHaveBeenCalledExactlyOnceWith(101, { estimatedHours: 10 }));
  });

  it('用户拟移除的环节已在后台变化时阻止旧草稿删除', async () => {
    api.getDesignWorkLogs.mockResolvedValueOnce(original).mockResolvedValueOnce(original)
      .mockResolvedValueOnce(original.map((row) => row.id === 101
        ? { ...row, updatedAt: '2026-12-05T01:00:00' } : row));
    const dialog = await openPlanner();
    fireEvent.click(await within(dialog).findByRole('checkbox', { name: '原型设计' }));
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));

    expect(await within(dialog).findByText(/有修改的设计环节已发生变化/)).toBeVisible();
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();
  });
});
