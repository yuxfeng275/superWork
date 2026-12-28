import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import RequirementsPage from './index';

const api = vi.hoisted(() => ({
  getRequirementOverview: vi.fn(),
  getProjects: vi.fn(),
  getBusinessLines: vi.fn(),
  getUsers: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));
vi.mock('@umijs/max', () => ({
  history: { push: vi.fn(), replace: vi.fn(), location: { pathname: '/requirements', search: '' } },
  useLocation: () => ({ pathname: '/requirements', search: '' }),
  useParams: () => ({}),
  useModel: () => ({ initialState: { currentUser: { id: 1, role: 'DIRECTOR' } } }),
}));

beforeEach(() => {
  vi.resetAllMocks();
  api.getProjects.mockResolvedValue({ records: [] });
  api.getBusinessLines.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [] });
  api.getRequirementOverview.mockResolvedValue({
    records: [
      { id: 1, reqNo: 'REQ-1', title: '待评估需求A', status: '待评估', dataSource: 'LOCAL' },
      { id: 2, reqNo: 'REQ-2', title: '开发中需求B', status: '开发中', dataSource: 'LOCAL' },
    ],
    total: 2,
    current: 1,
    size: 20,
    analysis: {},
  });
});
afterEach(cleanup);

describe('RequirementsPage multi-status filter', () => {
  it('sends comma-separated statuses without collapsing to single normalizedStatus', async () => {
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <RequirementsPage />
      </ConfigProvider>,
    );

    await screen.findByText('待评估需求A');
    expect(api.getRequirementOverview).toHaveBeenCalledTimes(1);

    // Open status multi-select and pick two statuses across different stages: 待评估 + 开发中
    const statusSelect = screen.getByLabelText('状态');
    fireEvent.mouseDown(statusSelect);
    fireEvent.click(await screen.findByTitle('待评估'));
    fireEvent.click(await screen.findByTitle('开发中'));

    fireEvent.click(screen.getByRole('button', { name: /查\s*询/ }));

    await waitFor(() => {
      const lastCall =
        api.getRequirementOverview.mock.calls[
          api.getRequirementOverview.mock.calls.length - 1
        ]?.[0];
      expect(lastCall).toMatchObject({
        statuses: '待评估,开发中',
      });
      expect(lastCall.normalizedStatus).toBeUndefined();
    });

    expect(screen.getByText('待评估需求A')).toBeInTheDocument();
    expect(screen.getByText('开发中需求B')).toBeInTheDocument();
  });
});
