import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { rememberBriefReturn } from '@/utils/briefReturn';
import RequirementsPage from './index';

const mocks = vi.hoisted(() => ({
  route: { pathname: '/requirements/19', state: undefined as unknown },
  go: vi.fn(),
  replace: vi.fn(),
  push: vi.fn(),
  getRequirementOverview: vi.fn(),
  getRequirementById: vi.fn(),
  getProjects: vi.fn(),
  getUsers: vi.fn(),
  getBusinessLines: vi.fn(),
}));

vi.mock('@umijs/max', () => ({
  useLocation: () => mocks.route,
  history: { location: mocks.route, go: mocks.go, replace: mocks.replace, push: mocks.push },
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: mocks }));

beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'error').mockImplementation(() => undefined as never);
  sessionStorage.clear();
  mocks.route.state = undefined;
  mocks.getRequirementOverview.mockResolvedValue({ records: [], total: 0, current: 1, size: 20 });
  mocks.getRequirementById.mockRejectedValue(new Error('synthetic unavailable'));
  mocks.getProjects.mockResolvedValue({ records: [] });
  mocks.getUsers.mockResolvedValue({ records: [] });
  mocks.getBusinessLines.mockResolvedValue({ records: [] });
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('需求详情不可查看时的晨报回程', () => {
  it('从已授权晨报打开不可查看的需求时，即使没有详情抽屉也能返回', async () => {
    mocks.route.state = rememberBriefReturn({
      sourceKey: 'workbench-origin', itemKey: '14-37-1', actionKey: '27', top: 90,
    });
    render(<RequirementsPage />);

    expect(await screen.findByText('这条需求暂时无法查看')).toBeVisible();
    expect(mocks.getRequirementById).toHaveBeenCalledWith('19');
    fireEvent.click(screen.getByRole('button', { name: '返回晨报' }));
    expect(mocks.go).toHaveBeenCalledExactlyOnceWith(-1);
    expect(mocks.push).not.toHaveBeenCalled();
  });

  it('直接访问时不会凭空出现晨报回程入口', async () => {
    render(<RequirementsPage />);
    await waitFor(() => expect(message.error).toHaveBeenCalledWith('需求详情加载失败'));
    expect(screen.queryByRole('button', { name: '返回晨报' })).not.toBeInTheDocument();
  });
});
