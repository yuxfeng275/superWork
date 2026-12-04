import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError, type AiAgentStreamEvent } from '@/services/superwork/api';
import { forgetAttachmentChecks } from './attachmentReceipts';
import { forgetConversationTurn } from './conversationTurn';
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
    Sender: Object.assign(({ prefix, header, value, disabled, readOnly, suffix, onChange, onSubmit }: {
      prefix: ReactNode;
      header: ReactNode;
      value: string;
      disabled: boolean;
      readOnly: boolean;
      suffix?: (original: ReactNode, info: {
        components: { SendButton: (props: { 'aria-label': string; disabled?: boolean }) => ReactNode };
      }) => ReactNode;
      onChange: (value: string) => void;
      onSubmit: (value: string) => void;
    }) => <>
      {prefix}
      {header}
      <textarea aria-label="合成消息" value={value} disabled={disabled} readOnly={readOnly}
        onChange={(event) => onChange(event.target.value)} />
      <button type="button" onClick={() => { onSubmit(value); onSubmit(value); }}>同时点击与回车</button>
      {suffix?.(null, { components: {
        SendButton: (props) => <button type="button" {...props} onClick={() => onSubmit(value)} />,
      } })}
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
  sessionStorage.clear();
  forgetConversationTurn(9);
  forgetConversationTurn(10);
  forgetAttachmentChecks(9);
  forgetAttachmentChecks(10);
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
    expect(mocks.uploadAiAgentAttachment.mock.calls.map(([id, file]) => [id, file]))
      .toEqual([[9, files[0]], [9, files[1]], [9, files[1]]]);
    expect(mocks.streamAiAgentRun.mock.calls[0][4]).toEqual([11, 12]);
    expect(await screen.findByText(/回复连接已中断。上轮结果待核对/)).toBeVisible();
    expect(screen.queryByText('internal detail unavailable')).not.toBeInTheDocument();
  });

  it('上翻后不抢位置，暂停显示时继续原流，完整完成后可恢复显示', async () => {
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
    let finish!: () => void;
    let signal!: AbortSignal;
    mocks.streamAiAgentRun.mockImplementation((_, _content, onEvent, streamSignal) => {
      event = onEvent;
      signal = streamSignal;
      return new Promise<void>((resolve) => { finish = resolve; });
    });

    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    await screen.findByRole('button', { name: '暂停显示回复' });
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
    fireEvent.click(screen.getByRole('button', { name: '暂停显示回复' }));
    expect(await screen.findByText('已暂停显示，AI 助手仍在回复。')).toBeVisible();
    await act(async () => {
      event({ type: 'message_delta', delta: { type: 'text_delta', text: ' 仍在后台接收' } });
      event({ type: 'run_end', newMessages: [{ role: 'assistant', content: '本轮的完整回复' }] });
      finish();
    });
    expect(signal.aborted).toBe(false);
    expect(screen.getByText('收到一部分')).toBeVisible();
    expect(screen.queryByText('本轮的完整回复')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '继续显示回复' }));
    expect(screen.getByText('本轮的完整回复')).toBeVisible();
    expect(screen.getByText('原始问题')).toBeVisible();
    expect(mocks.getAiAgentSession).toHaveBeenCalledTimes(1);
  });

  it('草稿、待发附件随会话切换隔离，别处发送后返回仍保留原草稿', async () => {
    mocks.getAiAgentSessions.mockResolvedValue([{ id: 9, title: '合成会话', messageCount: 0 },
      { id: 10, title: '另一会话', messageCount: 0 }]);
    mocks.getAiAgentSession.mockImplementation(async (id: number) => ({ id, title: '会话', messages: [] }));
    mocks.streamAiAgentRun.mockImplementation(async (_, _content, onEvent) => {
      onEvent({ type: 'run_end', newMessages: [{ role: 'assistant', content: '另一会话回复' }] });
    });
    const draft = await openAssistant();
    fireEvent.click(screen.getByRole('button', { name: '附件' }));
    fireEvent.change(screen.getByLabelText('选择合成附件'), { target: {
      files: [new File(['A'], '只属于会话A.txt')],
    } });
    expect(screen.getByText('只属于会话A.txt')).toBeVisible();

    fireEvent.click(screen.getByText('另一会话'));
    await waitFor(() => expect(draft).not.toBeDisabled());
    expect(draft).toHaveValue('');
    expect(screen.queryByText('只属于会话A.txt')).not.toBeInTheDocument();
    fireEvent.change(draft, { target: { value: '另一会话的问题' } });
    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    expect(await screen.findByText('另一会话回复')).toBeVisible();
    expect(mocks.streamAiAgentRun.mock.calls[0].slice(0, 2)).toEqual([10, '另一会话的问题']);
    expect(mocks.uploadAiAgentAttachment).not.toHaveBeenCalled();

    fireEvent.click(screen.getByText('合成会话'));
    await waitFor(() => expect(draft).toHaveValue('原始问题'));
    expect(screen.getByText('只属于会话A.txt')).toBeVisible();
  });

  it('慢会话历史不会覆盖后来选中的会话', async () => {
    mocks.getAiAgentSessions.mockResolvedValue([{ id: 9, title: '合成会话', messageCount: 0 },
      { id: 10, title: '另一会话', messageCount: 0 }]);
    let completeOld!: (value: unknown) => void;
    mocks.getAiAgentSession.mockReturnValueOnce(new Promise((resolve) => { completeOld = resolve; }))
      .mockResolvedValueOnce({ id: 10, title: '会话B', messages: [{ role: 'assistant', content: 'B 历史' }] });
    render(<AiAssistantPage />);
    fireEvent.click(await screen.findByText('合成会话'));
    fireEvent.click(screen.getByText('另一会话'));
    expect(await screen.findByText('B 历史')).toBeVisible();
    await act(async () => completeOld({ id: 9, title: '会话A',
      messages: [{ role: 'assistant', content: '过期 A 历史' }] }));
    expect(screen.getByText('B 历史')).toBeVisible();
    expect(screen.queryByText('过期 A 历史')).not.toBeInTheDocument();
  });

  it.each([
    { terminal: undefined }, { terminal: null }, { terminal: [{ role: 'assistant' }] },
    { terminal: [{ role: 'assistant', content: [null] }] },
  ])('没有可信终态 $terminal 时阻断同会话重发，切回保留部分回复和待核对状态',
    async ({ terminal }) => {
      mocks.getAiAgentSessions.mockResolvedValue([{ id: 9, title: '合成会话', messageCount: 0 },
        { id: 10, title: '另一会话', messageCount: 0 }]);
      mocks.getAiAgentSession.mockImplementation(async (id: number) => ({
        id, title: '会话',
        messages: [{ role: 'assistant', content: '历史中出现的其它回复' }],
      }));
      mocks.streamAiAgentRun.mockImplementationOnce(async (_, _content, onEvent) => {
        onEvent({ type: 'message_delta', delta: { type: 'text_delta', text: '这是断流前回复' } });
        if (terminal !== undefined) onEvent({ type: 'run_end', newMessages: terminal });
      });
      const draft = await openAssistant();
      const send = screen.getByRole('button', { name: '同时点击与回车' });
      fireEvent.click(send);
      expect(await screen.findByText(/回复连接已中断。上轮结果待核对/)).toBeVisible();
      expect(screen.getByText('这是断流前回复')).toBeVisible();
      expect(mocks.getAiAgentSession).toHaveBeenCalledTimes(1);

      fireEvent.change(draft, { target: { value: '同一会话试图重发' } });
      fireEvent.click(send);
      expect(mocks.streamAiAgentRun).toHaveBeenCalledTimes(1);

      fireEvent.click(screen.getByText('另一会话'));
      await waitFor(() => expect(draft).not.toBeDisabled());
      expect(screen.queryByText(/上轮结果待核对/)).not.toBeInTheDocument();
      fireEvent.click(screen.getByText('合成会话'));
      expect(await screen.findByText(/上轮结果待核对/)).toBeVisible();
      expect(screen.getByText('这是断流前回复')).toBeVisible();
      expect(draft).toHaveValue('同一会话试图重发');
      expect(JSON.parse(sessionStorage.getItem('sw-ai-pending-turn:9') ?? '{}').phase).toBe('sent');
      fireEvent.click(send);
      expect(mocks.streamAiAgentRun).toHaveBeenCalledTimes(1);
    },
  );


  it('上传时离开后重开同一会话，旧轮不能迟到发送，新轮须等占用释放', async () => {
    const old = render(<AiAssistantPage />);
    fireEvent.click(await screen.findByText('合成会话'));
    const oldDraft = screen.getByRole('textbox', { name: '合成消息' });
    await waitFor(() => expect(oldDraft).not.toBeDisabled());
    fireEvent.change(oldDraft, { target: { value: '旧组件的草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '附件' }));
    fireEvent.change(screen.getByLabelText('选择合成附件'), { target: {
      files: [new File(['old'], '旧附件.txt')],
    } });
    let finishOld!: (value: { id: number; fileName: string }) => void;
    mocks.uploadAiAgentAttachment.mockReturnValueOnce(
      new Promise((resolve) => { finishOld = resolve; }),
    );
    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    expect(mocks.uploadAiAgentAttachment).toHaveBeenCalledTimes(1);
    const signal: AbortSignal = mocks.uploadAiAgentAttachment.mock.calls[0][2];
    old.unmount();
    expect(signal.aborted).toBe(true);

    await openAssistant();
    expect(screen.getByText('此会话的上次发送正在收尾。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    expect(mocks.streamAiAgentRun).not.toHaveBeenCalled();

    await act(async () => finishOld({ id: 22, fileName: '旧附件.txt' }));
    await waitFor(() => expect(screen.queryByText('此会话的上次发送正在收尾。')).not.toBeInTheDocument());
    mocks.streamAiAgentRun.mockImplementationOnce(async (_, _content, onEvent) => {
      onEvent({ type: 'run_end', newMessages: [{ role: 'assistant', content: '新一次回复' }] });
    });
    fireEvent.click(screen.getByRole('button', { name: '同时点击与回车' }));
    expect(await screen.findByText('新一次回复')).toBeVisible();
    expect(mocks.streamAiAgentRun).toHaveBeenCalledTimes(1);
    expect(mocks.streamAiAgentRun.mock.calls[0].slice(0, 2)).toEqual([9, '原始问题']);
  });

});
