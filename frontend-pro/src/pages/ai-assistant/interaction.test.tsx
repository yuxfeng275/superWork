import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError, type AiAgentStreamEvent } from '@/services/superwork/api';
import AiAssistantPage from './index';

const mocks = vi.hoisted(() => ({
  getAiAgentSessions: vi.fn(),
  getAiAgentSession: vi.fn(),
  getAssistantModels: vi.fn(),
  getAiAgentConnectors: vi.fn(),
  getAiAgentUsage: vi.fn(),
  getAiProactiveSuggestions: vi.fn(),
  getJevStatus: vi.fn(),
  uploadAiAgentAttachment: vi.fn(),
  streamAiAgentRun: vi.fn(),
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: mocks,
}));

vi.mock('@ant-design/x', async (importOriginal) => {
  const antdX = await importOriginal<typeof import('@ant-design/x')>();
  return {
    ...antdX,
    Suggestion: ({ children }: { children: (handlers: {
      onTrigger: () => void;
      onKeyDown: () => void;
    }) => ReactNode }) => children({ onTrigger() {}, onKeyDown() {} }),
    Attachments: ({ items, onChange }: {
      items: Array<{ name: string }>;
      onChange: (event: { fileList: Array<{ name: string; originFileObj: File }> }) => void;
    }) => <>
      <input aria-label="选择合成附件" type="file" multiple onChange={(event) => onChange({
        fileList: Array.from(event.target.files ?? []).map((file) => ({
          name: file.name, originFileObj: file,
        })),
      })} />
      {items.map(({ name }) => <span key={name}>{name}</span>)}
    </>,
    Sender: Object.assign(({ prefix, header, value, disabled, readOnly, loading, onChange, onSubmit, onCancel }: {
      prefix: ReactNode;
      header: ReactNode;
      value: string;
      disabled: boolean;
      readOnly: boolean;
      loading: boolean;
      onChange: (value: string) => void;
      onSubmit: (value: string) => void;
      onCancel: () => void;
    }) => <>
      {prefix}
      {header}
      <textarea aria-label="合成消息" value={value} disabled={disabled} readOnly={readOnly}
        onChange={(event) => onChange(event.target.value)} />
      <button type="button" onClick={() => { onSubmit(value); onSubmit(value); }}>同时点击与回车</button>
      {loading ? <button type="button" onClick={onCancel}>停止接收回复</button> : null}
    </>, {
      Header: ({ children, open }: { children: ReactNode; open: boolean }) => open ? children : null,
    }),
    Bubble: Object.assign(antdX.Bubble, {
      List: ({ items }: { items: Array<{ key: string; content: string }> }) =>
        <div>{items.map((item) => <p key={item.key}>{item.content}</p>)}</div>,
    }),
  };
});

beforeEach(() => {
  vi.resetAllMocks();
  mocks.getAiAgentSessions.mockResolvedValue([{ id: 9, title: '合成会话', messageCount: 0 }]);
  mocks.getAiAgentSession.mockResolvedValue({ id: 9, title: '合成会话', messages: [] });
  mocks.getAssistantModels.mockResolvedValue([]);
  mocks.getAiAgentConnectors.mockResolvedValue([]);
  mocks.getAiAgentUsage.mockResolvedValue(undefined);
  mocks.getAiProactiveSuggestions.mockResolvedValue([]);
  mocks.getJevStatus.mockResolvedValue({ ready: true });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

async function openAssistant() {
  render(<AiAssistantPage />);
  fireEvent.click(await screen.findByText('合成会话'));
  const draft = screen.getByRole('textbox', { name: '合成消息' });
  await waitFor(() => expect(draft).not.toBeDisabled());
  fireEvent.change(draft, { target: { value: '原始问题' } });
  return draft;
}

describe('AI 助手发送与阅读位置', () => {
  it('上传阶段只认一次发送，失败完整保留输入，再次发送复用已上传附件', async () => {
    const draft = await openAssistant();
    const action = screen.getByRole('button', { name: '同时点击与回车' });
    const files = [new File(['a'], '一.txt'), new File(['b'], '二.txt')];
    fireEvent.click(screen.getByRole('button', { name: '附件' }));
    fireEvent.change(screen.getByLabelText('选择合成附件'), { target: { files } });
    let saveFirst!: (value: { id: number; fileName: string }) => void;
    const first = new Promise<{ id: number; fileName: string }>((resolve) => { saveFirst = resolve; });
    mocks.uploadAiAgentAttachment.mockReturnValueOnce(first)
      .mockRejectedValueOnce(new ApiRequestError('附件超过大小上限（10MB）', 400))
      .mockResolvedValueOnce({ id: 12, fileName: '二.txt' });
    mocks.streamAiAgentRun.mockImplementation(async (...args) => {
      const event = args[2] as (data: AiAgentStreamEvent) => void;
      event({ type: 'error', message: 'internal detail unavailable' });
    });

    fireEvent.click(action);
    expect(screen.getByText('正在上传附件')).toBeVisible();
    expect(mocks.uploadAiAgentAttachment).toHaveBeenCalledTimes(1);
    expect(mocks.streamAiAgentRun).not.toHaveBeenCalled();
    await act(async () => saveFirst({ id: 11, fileName: '一.txt' }));
    expect(await screen.findByText(/二.txt.*未能上传/)).toBeVisible();
    expect(draft).toHaveValue('原始问题');
    expect(screen.getByText('一.txt')).toBeVisible();
    expect(screen.getByText('二.txt')).toBeVisible();

    fireEvent.click(action);
    await waitFor(() => expect(mocks.streamAiAgentRun).toHaveBeenCalledTimes(1));
    expect(mocks.uploadAiAgentAttachment.mock.calls).toEqual([[9, files[0]], [9, files[1]], [9, files[1]]]);
    expect(mocks.streamAiAgentRun.mock.calls[0][4]).toEqual([11, 12]);
    expect(await screen.findByText('回复中断，已保留你的消息和已收到的回复。')).toBeVisible();
    expect(screen.queryByText('internal detail unavailable')).not.toBeInTheDocument();
  });

  it('上翻后新片段不抢位置，减少动态效果时可立即回到底部并保留停止前的实际文本', async () => {
    await openAssistant();
    const box = screen.getByRole('region', { name: '对话消息' });
    Object.defineProperties(box, {
      clientHeight: { configurable: true, value: 400 },
      scrollHeight: { configurable: true, value: 1200 },
    });
    const scroll = vi.fn((options: ScrollToOptions) => {
      box.scrollTop = Number(options.top) - box.clientHeight;
      fireEvent.scroll(box);
    });
    Object.defineProperty(box, 'scrollTo', { configurable: true, value: scroll });
    vi.spyOn(window, 'matchMedia').mockImplementation((query) => ({
      media: query,
      matches: query.includes('prefers-reduced-motion'),
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    }));
    let event!: (data: AiAgentStreamEvent) => void;
    mocks.streamAiAgentRun.mockImplementation((_, _content, onEvent, signal: AbortSignal) => {
      event = onEvent;
      return new Promise<void>((_resolve, reject) => {
        signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
      });
    });

    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    await screen.findByRole('button', { name: '停止接收回复' });
    box.scrollTop = 120;
    fireEvent.scroll(box);
    await act(async () => {
      event({ type: 'message_start' });
      event({ type: 'message_delta', delta: { type: 'text_delta', text: '收到一部分' } });
    });
    expect(screen.getByText('收到一部分')).toBeVisible();
    expect(box.scrollTop).toBe(120);

    fireEvent.click(screen.getByRole('button', { name: /回到最新/ }));
    expect(scroll).toHaveBeenCalledWith({ top: 1200, behavior: 'instant' });
    expect(screen.queryByRole('button', { name: /回到最新/ })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '停止接收回复' }));
    expect(await screen.findByText('已停止接收回复，已保留你的消息和已收到的回复。')).toBeVisible();
    expect(screen.getByText('原始问题')).toBeVisible();
    expect(screen.getByText('收到一部分')).toBeVisible();
  });
});
