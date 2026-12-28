import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PendingDeliveryReport } from '@/services/superwork/api';

const mocks = vi.hoisted(() => ({
  getPendingDelivery: vi.fn(),
}));

vi.mock('@/services/superwork/api', () => ({
  superworkApi: {
    getPendingDelivery: mocks.getPendingDelivery,
  },
}));

import PendingDeliveryPanel from './PendingDeliveryPanel';

const report: PendingDeliveryReport = {
  year: 2026,
  currentMonth: '2026-10',
  groups: [
    {
      month: '2026-10',
      label: '10月',
      warning: null,
      entryCount: 2,
      confirmedCount: 0,
      deliveredCount: 0,
      totalAmount: 212000,
      confirmedAmount: 0,
      deliveredAmount: 0,
      entries: [
        {
          id: 1,
          contractNo: 'CS-A',
          contractName: '甲公司服务合同',
          customer: '甲公司',
          itemDesc: '10 月服务费',
          receivableAmount: 106000,
          salesOwner: '张三',
          serviceEndDate: '2026-10-31',
          deliveryDate: null,
          delivered: false,
          expectedMonth: '2026-10',
          businessLineName: '云鹿定制',
          projectName: '皇家',
          overdue: false,
          confirmed: false,
          confirmedByName: null,
          confirmedAt: null,
        },
        {
          id: 2,
          contractNo: 'CS-B',
          contractName: '乙公司服务合同',
          customer: '乙公司',
          itemDesc: '10 月服务费',
          receivableAmount: 106000,
          salesOwner: '李四',
          serviceEndDate: null,
          deliveryDate: null,
          delivered: false,
          expectedMonth: '2026-10',
          businessLineName: '云鹿定制',
          projectName: '飞鹤',
          overdue: false,
          confirmed: false,
          confirmedByName: null,
          confirmedAt: null,
        },
      ],
    },
  ],
};

const ENTRY_A_TEXT = [
  '合同号：CS-A',
  '合同名称：甲公司服务合同',
  '客户：甲公司',
  '款项内容：10 月服务费',
  '服务结束时间：2026-10-31',
  '提交人：张三',
].join('\n');

describe('PendingDeliveryPanel 复制', () => {
  beforeEach(() => {
    mocks.getPendingDelivery.mockReset();
    mocks.getPendingDelivery.mockResolvedValue(report);
    vi.spyOn(message, 'success').mockImplementation((() => undefined) as any);
    vi.spyOn(message, 'error').mockImplementation((() => undefined) as any);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: vi.fn().mockResolvedValue(undefined) },
    });
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: undefined,
    });
  });

  it('行内「复制」复制单条合同的六个字段', async () => {
    render(<PendingDeliveryPanel year={2026} onChanged={() => {}} />);
    await screen.findByText('CS-A');

    const rowCopyLinks = screen
      .getAllByText('复制')
      .filter((el) => el.tagName === 'A');
    expect(rowCopyLinks).toHaveLength(2);
    fireEvent.click(rowCopyLinks[0]);

    await waitFor(() =>
      expect(navigator.clipboard.writeText).toHaveBeenCalledWith(ENTRY_A_TEXT),
    );
  });

  it('分组「复制未确认」一次性复制本组未确认合同（空行分隔）', async () => {
    render(<PendingDeliveryPanel year={2026} onChanged={() => {}} />);
    await screen.findByText('CS-A');

    fireEvent.click(screen.getByRole('button', { name: '复制未确认（2 笔）' }));

    await waitFor(() => {
      const copied = (navigator.clipboard.writeText as ReturnType<typeof vi.fn>)
        .mock.calls[0][0] as string;
      expect(copied.split('\n\n')).toHaveLength(2);
      expect(copied).toContain('合同号：CS-A');
      expect(copied).toContain('合同号：CS-B');
      expect(copied).toContain('服务结束时间：缺失');
      expect(copied).toContain('提交人：李四');
    });
  });

  it('已确认且工时系统已补录交付时间的合同展示「已交付」标记与交付日期，且不提供取消确认', async () => {
    mocks.getPendingDelivery.mockResolvedValue({
      year: 2026,
      currentMonth: '2026-10',
      groups: [
        {
          month: '2026-10',
          label: '2026年10月',
          warning: null,
          entryCount: 2,
          confirmedCount: 2,
          deliveredCount: 1,
          totalAmount: 212000,
          confirmedAmount: 212000,
          deliveredAmount: 106000,
          entries: [
            {
              id: 11,
              contractNo: 'CS-DONE',
              contractName: '已交付合同',
              customer: '甲公司',
              itemDesc: '10 月服务费',
              receivableAmount: 106000,
              salesOwner: '张三',
              serviceEndDate: '2026-10-31',
              deliveryDate: '2026-10-25',
              delivered: true,
              expectedMonth: '2026-10',
              businessLineName: '云鹿定制',
              projectName: '皇家',
              overdue: false,
              confirmed: true,
              confirmedByName: '王五',
              confirmedAt: '2026-10-10 10:00:00',
            },
            {
              id: 12,
              contractNo: 'CS-WAIT',
              contractName: '已确认未交付合同',
              customer: '乙公司',
              itemDesc: '10 月服务费',
              receivableAmount: 106000,
              salesOwner: '李四',
              serviceEndDate: '2026-10-31',
              deliveryDate: null,
              delivered: false,
              expectedMonth: '2026-10',
              businessLineName: '云鹿定制',
              projectName: '飞鹤',
              overdue: false,
              confirmed: true,
              confirmedByName: '王五',
              confirmedAt: '2026-10-10 10:00:00',
            },
          ],
        },
      ],
    });

    render(<PendingDeliveryPanel year={2026} onChanged={() => {}} />);
    await screen.findByText('CS-DONE');

    expect(screen.getByText('已交付')).toBeTruthy();
    expect(screen.getByText('交付于 2026-10-25')).toBeTruthy();
    expect(screen.getByText(/已交付 1 笔/)).toBeTruthy();
    // 只有未交付的 CS-WAIT 提供「取消确认」
    expect(screen.getAllByText('取消确认')).toHaveLength(1);
  });
});
