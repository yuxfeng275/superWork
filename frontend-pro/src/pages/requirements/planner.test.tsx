import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider, message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import RequirementsPage from './index';

const api = vi.hoisted(() => ({
  getRequirementOverview: vi.fn(), getRequirementById: vi.fn(), getProjects: vi.fn(),
  getUsers: vi.fn(), getBusinessLines: vi.fn(), getRequirementEvaluation: vi.fn(),
  getRequirementConfirmation: vi.fn(), getRequirementDelivery: vi.fn(), getRequirementTasks: vi.fn(),
  getDesignWorkLogs: vi.fn(), getRequirementDesignPlan: vi.fn(), saveRequirementDesignPlan: vi.fn(),
  createDesignWorkLog: vi.fn(), updateDesignWorkLog: vi.fn(), deleteDesignWorkLog: vi.fn(),
}));
vi.mock('@umijs/max', () => ({
  useLocation: () => ({ pathname: '/requirements/19' }),
  history: { push: vi.fn() },
}));
vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: api,
}));

const original = [
  { id: 101, workType: '原型设计', estimatedHours: 5 },
  { id: 102, workType: 'UI设计', estimatedHours: 6 },
  { id: 103, workType: '技术方案设计', estimatedHours: 7 },
].map((row) => ({
  ...row, requirementId: 19, designerId: 8,
  plannedCompletedAt: '2026-12-12T13:00:00', updatedAt: '2026-12-05T00:00:00',
}));

const version = '1'.repeat(64);
const snapshot = { version, entries: original };
const changedHours = (estimatedHours: number) => ({
  workType: '原型设计', selected: true, estimatedHours, plannedCompletedAt: '2026-12-12T13:00:00',
});

beforeEach(() => {
  vi.resetAllMocks();
  // rc-util 在 test 环境给 Drawer 和 Modal 都返回 "test-id"，会让两个标题错误共享同一可访问 ID。
  vi.stubEnv('NODE_ENV', 'development');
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
  api.getRequirementDesignPlan.mockResolvedValue(snapshot);
  api.saveRequirementDesignPlan.mockImplementation(async (_id, _version, changes) => ({
    version: '3'.repeat(64),
    entries: original.map((item) => {
      const change = changes.find((row: { workType: string }) => row.workType === item.workType);
      return change ? { ...item, estimatedHours: change.estimatedHours,
        plannedCompletedAt: change.plannedCompletedAt } : item;
    }),
  }));
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});

async function openPlanner() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><RequirementsPage /></ConfigProvider>);
  fireEvent.click(await screen.findByRole('button', { name: '设计规划' }));
  return screen.findByRole('dialog', { name: '配置设计规划' });
}

async function expectVisibleMessage(dialog: HTMLElement, text: string | RegExp) {
  const messageNode = await within(dialog).findByText(text);
  await waitFor(() => expect(messageNode).toBeVisible());
}

describe('设计规划保存必须基于当前需求的完整读取', () => {
  it('首次读取失败前没有可写配置，恢复后只修改一项，另外两项不写不删', async () => {
    api.getRequirementDesignPlan.mockRejectedValueOnce(new Error('synthetic unavailable'));
    const dialog = await openPlanner();
    await expectVisibleMessage(dialog, '设计规划暂时无法读取，请重试。');
    const save = within(dialog).getByRole('button', { name: '保存规划' });
    expect(save).toBeDisabled();
    expect(within(dialog).queryByRole('checkbox', { name: '原型设计' })).not.toBeInTheDocument();
    fireEvent.click(save);
    expect(api.saveRequirementDesignPlan).not.toHaveBeenCalled();
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '重试读取规划' }));
    expect(await within(dialog).findByRole('checkbox', { name: '技术方案设计' })).toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: 'UI设计' })).toBeChecked();
    fireEvent.change(within(dialog).getByRole('spinbutton', { name: '原型设计工时' }), { target: { value: '10' } });
    fireEvent.click(save);

    await waitFor(() => expect(api.saveRequirementDesignPlan)
      .toHaveBeenCalledExactlyOnceWith(19, version, [changedHours(10)]));
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();
  });

  it('保存前再次读取失败时保留编辑，任何环节都不写入', async () => {
    api.getRequirementDesignPlan.mockResolvedValueOnce(snapshot)
      .mockRejectedValueOnce(new Error('synthetic pre-save failure'));
    const dialog = await openPlanner();
    const hours = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(hours, { target: { value: '10' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));

    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);
    expect(Number(hours.getAttribute('aria-valuenow'))).toBe(10);
    expect(api.saveRequirementDesignPlan).not.toHaveBeenCalled();
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));
    await waitFor(() => expect(api.saveRequirementDesignPlan)
      .toHaveBeenCalledExactlyOnceWith(19, version, [changedHours(10)]));
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
  });

  it('用户拟移除的环节已在后台变化时阻止旧草稿删除', async () => {
    api.getRequirementDesignPlan.mockResolvedValueOnce(snapshot).mockResolvedValueOnce({
      version: '2'.repeat(64),
      entries: original.map((row) => row.id === 101
        ? { ...row, updatedAt: '2026-12-05T01:00:00' } : row),
    });
    const dialog = await openPlanner();
    fireEvent.click(await within(dialog).findByRole('checkbox', { name: '原型设计' }));
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));

    await expectVisibleMessage(dialog, /有修改的设计环节已发生变化/);
    expect(api.saveRequirementDesignPlan).not.toHaveBeenCalled();
    expect(api.updateDesignWorkLog).not.toHaveBeenCalled();
    expect(api.createDesignWorkLog).not.toHaveBeenCalled();
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();
  });

  it('上一笔已落库但回执丢失，再改回原值会按实际快照提交回退', async () => {
    const savedVersion = '2'.repeat(64);
    api.getRequirementDesignPlan.mockResolvedValueOnce(snapshot).mockResolvedValueOnce(snapshot)
      .mockResolvedValueOnce({ version: savedVersion, entries: original.map((row) =>
        row.id === 101 ? { ...row, estimatedHours: 10, updatedAt: '2026-12-05T01:00:00' } : row) });
    api.saveRequirementDesignPlan.mockRejectedValueOnce(new Error('synthetic lost response'));
    const dialog = await openPlanner();
    const hours = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    expect(within(dialog).getAllByText('记录人：设计测试账号').length).toBe(3);
    fireEvent.change(hours, { target: { value: '10' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));
    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);

    fireEvent.change(hours, { target: { value: '5' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));
    await waitFor(() => expect(api.saveRequirementDesignPlan.mock.calls).toEqual([
      [19, version, [changedHours(10)]],
      [19, savedVersion, [changedHours(5)]],
    ]));
  });


  it('保存响应没有实际回执时保留修改，不反馈已保存', async () => {
    api.saveRequirementDesignPlan.mockResolvedValueOnce(undefined);
    const dialog = await openPlanner();
    const hours = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(hours, { target: { value: '10' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '保存规划' }));

    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);
    expect(Number(hours.getAttribute('aria-valuenow'))).toBe(10);
    expect(message.success).not.toHaveBeenCalled();
  });


  it('待核对的 A 变成第三种值后，即使另外修改 B 也整批零写并保留草稿', async () => {
    api.getRequirementDesignPlan.mockResolvedValueOnce(snapshot).mockResolvedValueOnce(snapshot)
      .mockResolvedValueOnce({
        version: '5'.repeat(64),
        entries: original.map((row) => row.id === 101
          ? { ...row, estimatedHours: 8, updatedAt: '2026-12-05T02:00:00' } : row),
      });
    api.saveRequirementDesignPlan.mockRejectedValueOnce(new Error('synthetic lost response'));
    const dialog = await openPlanner();
    const first = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(first, { target: { value: '10' } });
    const save = within(dialog).getByRole('button', { name: '保存规划' });
    fireEvent.click(save);
    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);

    const second = within(dialog).getByRole('spinbutton', { name: 'UI设计工时' });
    fireEvent.change(first, { target: { value: '5' } });
    fireEvent.change(second, { target: { value: '11' } });
    fireEvent.click(save);

    await expectVisibleMessage(dialog, /有修改的设计环节「原型设计」已变化/);
    expect(api.saveRequirementDesignPlan).toHaveBeenCalledExactlyOnceWith(19, version, [changedHours(10)]);
    expect(Number(first.getAttribute('aria-valuenow'))).toBe(5);
    expect(Number(second.getAttribute('aria-valuenow'))).toBe(11);
  });


  it('新增回执丢失后不把他人创建的同值记录当作自己的，不发送取消删除', async () => {
    const onlyPrototype = { version, entries: [original[0]] };
    api.getRequirementDesignPlan.mockResolvedValueOnce(onlyPrototype)
      .mockResolvedValueOnce(onlyPrototype)
      .mockResolvedValueOnce({
        version: '6'.repeat(64),
        entries: [original[0], { ...original[1], id: 201, designerId: 25,
          plannedCompletedAt: '2026-12-13T00:00:00' }],
      });
    api.saveRequirementDesignPlan.mockRejectedValueOnce(new Error('synthetic create response lost'));
    const dialog = await openPlanner();
    const next = await within(dialog).findByRole('checkbox', { name: 'UI设计' });
    fireEvent.click(next);
    const nextCard = next.closest('.ant-card') as HTMLElement;
    fireEvent.change(within(nextCard).getByRole('spinbutton', { name: 'UI设计工时' }),
      { target: { value: '6' } });
    fireEvent.change(within(nextCard).getByPlaceholderText('计划完成日期 YYYY-MM-DD'),
      { target: { value: '2026-12-13' } });
    const save = within(dialog).getByRole('button', { name: '保存规划' });
    fireEvent.click(save);
    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);

    fireEvent.click(next);
    const prototypeHours = within(dialog).getByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(prototypeHours, { target: { value: '9' } });
    fireEvent.click(save);

    await expectVisibleMessage(dialog, /待核对的新增设计环节「UI设计」已有记录/);
    expect(api.saveRequirementDesignPlan).toHaveBeenCalledExactlyOnceWith(19, version, [{
      workType: 'UI设计', selected: true, estimatedHours: 6, plannedCompletedAt: '2026-12-13T00:00:00',
    }]);
    expect(api.deleteDesignWorkLog).not.toHaveBeenCalled();
    expect(next).not.toBeChecked();
    expect(Number(prototypeHours.getAttribute('aria-valuenow'))).toBe(9);
  });


  it('待核对计划仍是同日但具体时间从 13 点变为 17 点时不认作已保存', async () => {
    api.getRequirementDesignPlan.mockResolvedValueOnce(snapshot).mockResolvedValueOnce(snapshot)
      .mockResolvedValueOnce({
        version: '7'.repeat(64),
        entries: original.map((row) => row.id === 101
          ? { ...row, estimatedHours: 10, plannedCompletedAt: '2026-12-12T17:00:00',
              updatedAt: '2026-12-05T02:00:00' } : row),
      });
    api.saveRequirementDesignPlan.mockRejectedValueOnce(new Error('synthetic lost response'));
    const dialog = await openPlanner();
    const first = await within(dialog).findByRole('spinbutton', { name: '原型设计工时' });
    fireEvent.change(first, { target: { value: '10' } });
    const save = within(dialog).getByRole('button', { name: '保存规划' });
    fireEvent.click(save);
    await expectVisibleMessage(dialog, /暂时无法核对或保存规划/);

    const selected = within(dialog).getByRole('checkbox', { name: '原型设计' });
    const second = within(dialog).getByRole('spinbutton', { name: 'UI设计工时' });
    fireEvent.click(selected);
    fireEvent.change(second, { target: { value: '11' } });
    fireEvent.click(save);

    await expectVisibleMessage(dialog, /有修改的设计环节「原型设计」已变化/);
    expect(api.saveRequirementDesignPlan).toHaveBeenCalledExactlyOnceWith(19, version, [changedHours(10)]);
    expect(selected).not.toBeChecked();
    expect(Number(second.getAttribute('aria-valuenow'))).toBe(11);
  });

});
