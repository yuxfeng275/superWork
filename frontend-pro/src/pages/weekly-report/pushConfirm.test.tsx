import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { WeeklyReportVO } from '@/services/superwork/api';
import ReportDrawer from './ReportDrawer';

const api = vi.hoisted(() => ({
  getWeeklyReport: vi.fn(),
  getWeeklyFacts: vi.fn(),
  getWeeklyGenerationModel: vi.fn(),
  pushWeeklyWecom: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

const confirmedReport: WeeklyReportVO = {
  id: 42,
  weekStartDate: '2026-12-21',
  periodEndDate: '2026-12-27',
  status: 'CONFIRMED',
  canManage: true,
  coreWork: '本周进展顺利',
  kpiSection: '',
  risks: '',
  nextWeekPlan: '下周继续推进',
  minutesMarkdown: '',
  wecomPushStatus: 'PENDING',
} as unknown as WeeklyReportVO;

beforeEach(() => {
  vi.resetAllMocks();
  api.getWeeklyReport.mockResolvedValue(confirmedReport);
  api.getWeeklyFacts.mockResolvedValue(null);
  api.getWeeklyGenerationModel.mockResolvedValue(null);
  api.pushWeeklyWecom.mockResolvedValue({
    ...confirmedReport,
    wecomPushStatus: 'SUCCESS',
  });
});
afterEach(cleanup);

describe('ReportDrawer wecom push Popconfirm', () => {
  it('requires Popconfirm confirmation before calling pushWeeklyWecom', async () => {
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <ReportDrawer
          open
          weekStart="2026-12-21"
          onClose={vi.fn()}
        />
      </ConfigProvider>,
    );

    const pushBtn = await screen.findByRole('button', { name: /推\s*送/ });
    fireEvent.click(pushBtn);

    // Must not fire immediately on single click
    expect(api.pushWeeklyWecom).not.toHaveBeenCalled();
    expect(await screen.findByText('确认推送周报到企微群？')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /确认推送/ }));

    await waitFor(() => {
      expect(api.pushWeeklyWecom).toHaveBeenCalledWith(42);
    });
  });
});
