import { afterEach, describe, expect, it, vi } from 'vitest';
import { completedAiAgentMessages, superworkApi } from './api';

afterEach(() => vi.unstubAllGlobals());

describe('AI 助手的事件流', () => {
  it('读取真实服务端 event 行，并兼容旧内嵌类型、跨块换行与中文正文', async () => {
    const body = new TextEncoder().encode([
      ': ping\r\n\r\n',
      'event: message_start\r\ndata: {"index":0}\r\n\r\n',
      'event: message_delta\r\ndata: {"delta":{"type":"text_delta","text":"真正的回复"}}\r\n\r\n',
      'data: {"type":"jev_decision","ready":true}\n\n',
      'event: run_end\r\ndata: {"newMessages":[]}\r\n\r\n',
    ].join(''));
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        for (let i = 0; i < body.length; i += 5) controller.enqueue(body.slice(i, i + 5));
        controller.close();
      },
    });
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(stream)));
    const event = vi.fn();

    await superworkApi.streamAiAgentRun(9, '合成问题', event);

    expect(event.mock.calls.map(([frame]) => frame)).toEqual([
      { type: 'message_start', index: 0 },
      { type: 'message_delta', delta: { type: 'text_delta', text: '真正的回复' } },
      { type: 'jev_decision', ready: true },
      { type: 'run_end', newMessages: [] },
    ]);
  });

  it('无法解码的错误事件仍然被识别为错误，不当作回复正文', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(
      new Response('event: error\ndata: synthetic raw error\n\n'),
    ));
    const event = vi.fn();

    await superworkApi.streamAiAgentRun(9, '合成问题', event);

    expect(event).toHaveBeenCalledExactlyOnceWith({ type: 'error' });
  });

  it.each([
    '',
    'event: run_end\ndata: {"newMessages": [{"role":"assistant","content":"不完整"}]}\n',
  ])('缺完整结束帧时只派发已到达的回复内容', async (tail) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(
      'event: message_delta\ndata: {"delta":{"type":"text_delta","text":"已收到"}}\n\n' + tail,
    )));
    const event = vi.fn();

    await superworkApi.streamAiAgentRun(9, '合成问题', event);

    expect(event).toHaveBeenCalledExactlyOnceWith({
      type: 'message_delta', delta: { type: 'text_delta', text: '已收到' },
    });
  });

  it.each([
    { payload: null }, { payload: {} }, { payload: [null] }, { payload: [{ role: 'assistant' }] },
    { payload: [{ role: 'assistant', content: [null] }] },
    { payload: [{ role: 'assistant', content: [{ type: 'text', text: 2 }] }] },
    { payload: [{ role: 'assistant', content: [{ type: 'toolCall', id: 't1', name: 'read', arguments: [] }] }] },
    { payload: [{ role: 'agent', content: [] }] },
  ])('拒绝无效结束载荷 $payload', ({ payload }) => {
    expect(completedAiAgentMessages({ type: 'run_end', newMessages: payload })).toBeUndefined();
  });


  it('保留合法的空终态、文本、思考、工具调用与 toolResult', () => {
    const messages = [
      { role: 'user', content: '合成输入' },
      { role: 'assistant', content: [] },
      { role: 'assistant', content: [
        { type: 'text', text: '已完成' },
        { type: 'thinking', thinking: '合成思考' },
        { type: 'toolCall', id: 'call-1', name: 'query', arguments: {} },
      ] },
      { role: 'toolResult', toolCallId: 'call-1', content: [{ type: 'text', text: '合成结果' }] },
    ];
    expect(completedAiAgentMessages({ type: 'run_end', newMessages: [] })).toEqual([]);
    expect(completedAiAgentMessages({ type: 'run_end', newMessages: messages })).toEqual(messages);
  });

});
