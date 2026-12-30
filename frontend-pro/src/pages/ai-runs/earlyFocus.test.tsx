import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import AiRunsPage from './index';

const mocks = vi.hoisted(() => ({
  afterOpenChange: undefined as ((open: boolean) => void) | undefined,
  listAiRuns: vi.fn(),
  getAiRunMetrics: vi.fn(),
  getAiRun: vi.fn(),
  listProjects: vi.fn(),
}));
vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: mocks,
}));
vi.mock('@/services/superwork/projectSpaceApi', () => ({
  projectSpaceApi: {
    listProjects: mocks.listProjects,
  },
}));
vi.mock('antd', async (importOriginal) => ({
  ...await importOriginal<typeof import('antd')>(),
  Drawer: ({ open, onClose, afterOpenChange, children }: {
    open: boolean;
    onClose: () => void;
    afterOpenChange: (open: boolean) => void;
    children: ReactNode;
  }) => {
    mocks.afterOpenChange = afterOpenChange;
    // rc-drawer 提前关闭时直接卸载，无 afterOpenChange(false)。
    return open ? <dialog open>{children}<button type="button" onClick={onClose}>关闭抽屉</button></dialog> : null;
  },
}));

afterEach(cleanup);

async function mountAiRuns() {
  mocks.listProjects.mockResolvedValue([]);
  mocks.getAiRunMetrics.mockResolvedValue({
    days: 7,
    totalRuns: 2,
    succeededRuns: 2,
    partialRuns: 0,
    failedRuns: 0,
    cancelledRuns: 0,
    runningRuns: 0,
    waitingHumanRuns: 0,
    unknownRuns: 0,
    completionRate: 1,
    avgDurationMs: 12000,
    totalInvocations: 4,
    unknownInvocations: 0,
  });
  mocks.listAiRuns.mockResolvedValue([{ id: 1, runNo: '批次 A', status: 'SUCCEEDED' },
    { id: 2, runNo: '批次 B', status: 'SUCCEEDED' }]);
  mocks.getAiRun.mockReturnValue(new Promise(() => {}));
  render(<QueryClientProvider client={new QueryClient()}><AiRunsPage /></QueryClientProvider>);
  return screen.findByRole('button', { name: '批次 A' });
}

describe('运行详情的入场与焦点', () => {
  it('入场未完成就关闭也能还焦，不依赖退场回调', async () => {
    const trigger = await mountAiRuns();
    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole('button', { name: '关闭抽屉' }));

    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it('提前关闭后立即打开另一笔，旧还焦和退场通知都不会夺走新抽屉焦点', async () => {
    const trigger = await mountAiRuns();
    const focus = vi.spyOn(trigger, 'focus');
    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole('button', { name: '关闭抽屉' }));
    fireEvent.click(screen.getByRole('button', { name: '批次 B' }));
    const current = screen.getByRole('button', { name: '关闭抽屉' });
    current.focus();

    await act(async () => {
      mocks.afterOpenChange?.(false);
      await new Promise<number>((resolve) => window.requestAnimationFrame(resolve));
    });

    expect(current).toHaveFocus();
    expect(focus).not.toHaveBeenCalled();
  });
});
