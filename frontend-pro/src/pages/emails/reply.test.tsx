import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { EmailMessageDetail } from '@/services/superwork/api';
import EmailsPage from './index';

const api = vi.hoisted(() => ({
  getEmailAccount: vi.fn(), getEmailProjectGroups: vi.fn(), getEmailSenderCompanyGroups: vi.fn(),
  getEmailSyncStatus: vi.fn(), getEmailGroupingStatus: vi.fn(), getEmailWeComMapping: vi.fn(),
  getEmailValueMetrics: vi.fn(), getProjects: vi.fn(), getUsers: vi.fn(), getEmailDigest: vi.fn(),
  getEmailMessages: vi.fn(), getEmailMessage: vi.fn(), getEmailActions: vi.fn(), replyEmail: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

const mail = (id: number, subject: string, fromAddress: string): EmailMessageDetail => ({
  id, messageId: `<mail-${id}@example.test>`, subject, fromAddress, receivedAt: '2026-12-01T10:00', hasAttachments: false, attachmentCount: 0,
  attachments: [], toAddresses: [], ccAddresses: [], textBody: '合成邮件原文',
  interpretation: { status: 'PENDING', keyPoints: [], actionItems: [], risks: [] },
});
const a = mail(101, '合成主题 A', 'sender-a@example.test');
const b = mail(102, '合成主题 B', 'sender-b@example.test');

beforeEach(() => {
  vi.resetAllMocks();
  api.getEmailAccount.mockResolvedValue({ configured: true, emailAddress: 'owner@example.test' });
  api.getEmailProjectGroups.mockResolvedValue([]);
  api.getEmailSenderCompanyGroups.mockResolvedValue([]);
  api.getEmailSyncStatus.mockResolvedValue({ status: 'IDLE' });
  api.getEmailGroupingStatus.mockResolvedValue({ status: 'IDLE' });
  api.getEmailWeComMapping.mockResolvedValue(undefined);
  api.getEmailValueMetrics.mockResolvedValue(undefined);
  api.getProjects.mockResolvedValue({ records: [] });
  api.getUsers.mockResolvedValue({ records: [] });
  api.getEmailDigest.mockResolvedValue(undefined);
  api.getEmailMessages.mockResolvedValue({ records: [a, b], total: 2, size: 20, current: 1 });
  api.getEmailMessage.mockImplementation(async (id: number) => id === a.id ? a : b);
  api.getEmailActions.mockResolvedValue([]);
});
afterEach(cleanup);

async function openFirst() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><EmailsPage /></ConfigProvider>);
  const first = await screen.findByText(a.subject!);
  fireEvent.click(first);
  const drawer = await screen.findByRole('dialog', { name: '邮件详情' });
  await within(drawer).findByText('收件人：sender-a@example.test');
  return drawer;
}

const editor = (drawer: HTMLElement) => within(drawer).getByRole('textbox', { name: '回复正文' });

describe('邮件回复按实际目标隔离', () => {
  it('A 的草稿不会进入 B 的回复框，回 A 能继续编辑', async () => {
    const drawer = await openFirst();
    fireEvent.change(editor(drawer), { target: { value: '收件人 A 的原草稿' } });
    fireEvent.click(within(drawer).getByRole('button', { name: '下一封' }));

    expect(await within(drawer).findByText('收件人：sender-b@example.test')).toBeVisible();
    expect(editor(drawer)).toHaveValue('');
    expect(within(drawer).getByRole('button', { name: '发送回复' })).toBeDisabled();
    fireEvent.click(within(drawer).getByRole('button', { name: '上一封' }));
    await within(drawer).findByText('收件人：sender-a@example.test');
    expect(editor(drawer)).toHaveValue('收件人 A 的原草稿');
    expect(api.replyEmail).not.toHaveBeenCalled();
  });

  it('A 的迟到发送回执只清 A 未修改的草稿，不清 B 的文字', async () => {
    let complete!: (result: unknown) => void;
    api.replyEmail.mockReturnValue(new Promise((resolve) => { complete = resolve; }));
    const drawer = await openFirst();
    fireEvent.change(editor(drawer), { target: { value: '仅发给收件人 A' } });
    fireEvent.click(within(drawer).getByRole('button', { name: '发送回复' }));
    expect(api.replyEmail).toHaveBeenCalledExactlyOnceWith(101, '仅发给收件人 A');

    fireEvent.click(within(drawer).getByRole('button', { name: '下一封' }));
    await within(drawer).findByText('收件人：sender-b@example.test');
    fireEvent.change(editor(drawer), { target: { value: '收件人 B 的新草稿' } });
    await act(async () => complete({ replyId: 1, status: 'SENT' }));

    expect(editor(drawer)).toHaveValue('收件人 B 的新草稿');
    expect(within(drawer).queryByText('此邮件的回复已发送。')).not.toBeInTheDocument();
    fireEvent.click(within(drawer).getByRole('button', { name: '上一封' }));
    expect(await within(drawer).findByText('此邮件的回复已发送。')).toBeVisible();
    expect(editor(drawer)).toHaveValue('');
  });

  it('B 详情失败不显示 A 或允许向错误的地址发送，重试后只显示 B', async () => {
    api.getEmailMessage.mockResolvedValueOnce(a)
      .mockRejectedValueOnce(new Error('synthetic denied')).mockResolvedValueOnce(b);
    const drawer = await openFirst();
    fireEvent.change(editor(drawer), { target: { value: 'A 的草稿不应出现在 B' } });
    fireEvent.click(within(drawer).getByRole('button', { name: '下一封' }));

    expect(await within(drawer).findByText('邮件详情暂时无法查看')).toBeVisible();
    expect(within(drawer).queryByRole('button', { name: '发送回复' })).not.toBeInTheDocument();
    fireEvent.click(within(drawer).getByRole('button', { name: '重试读取邮件' }));
    expect(await within(drawer).findByText('收件人：sender-b@example.test')).toBeVisible();
    expect(editor(drawer)).toHaveValue('');
    await waitFor(() => expect(api.getEmailMessage.mock.calls).toEqual([[101], [102], [102]]));
  });
});
