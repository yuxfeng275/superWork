import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SystemWorkflowPage from './index';

const api = vi.hoisted(() => ({
  getWorkflowConfigs: vi.fn(), getWorkflowStatusOptions: vi.fn(), createWorkflowConfig: vi.fn(),
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

const storageKey = 'workflow-canvas-layouts-v1';
let frames: Map<number, FrameRequestCallback>;
let persist: ReturnType<typeof vi.spyOn>;

beforeEach(() => {
  vi.resetAllMocks();
  localStorage.clear();
  api.getWorkflowConfigs.mockResolvedValue([]);
  api.getWorkflowStatusOptions.mockResolvedValue({ '合成流程': ['待设计', '设计中'] });
  let frameId = 0;
  frames = new Map();
  vi.spyOn(window, 'requestAnimationFrame').mockImplementation((callback) => {
    frames.set(++frameId, callback);
    return frameId;
  });
  vi.spyOn(window, 'cancelAnimationFrame').mockImplementation((id) => { frames.delete(id); });
  persist = vi.spyOn(localStorage, 'setItem');
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

async function openCanvas() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><SystemWorkflowPage /></ConfigProvider>);
  const label = await screen.findByText('待设计');
  const node = label.closest('article') as HTMLElement;
  const canvas = node.closest('.sw-workflow-canvas') as HTMLElement;
  vi.spyOn(canvas, 'getBoundingClientRect').mockReturnValue(new DOMRect(100, 50, 1280, 680));
  return { canvas, node, handle: node.querySelector('header') as HTMLElement };
}

function runFrame() {
  act(() => {
    const callbacks = [...frames.values()];
    frames.clear();
    callbacks.forEach((callback) => callback(12));
  });
}

const start = { pointerId: 5, clientX: 190, clientY: 140, button: 0, pointerType: 'mouse' };

describe('工作流画布拖动和连线', () => {
  it('多个移动合到同一帧，只在有效松手时保存最终布局一次', async () => {
    const { node, handle } = await openCanvas();
    runFrame();
    fireEvent.pointerDown(handle, start);
    fireEvent.pointerMove(window, { ...start, clientX: 280, clientY: 200 });
    fireEvent.pointerMove(window, { ...start, clientX: 350, clientY: 260 });

    expect(frames.size).toBe(1);
    expect(node.style.transform).toBe('translate(80px, 80px)');
    expect(persist).not.toHaveBeenCalled();
    runFrame();
    expect(node.style.transform).toBe('translate(240px, 200px)');
    expect(persist).not.toHaveBeenCalled();

    fireEvent.pointerMove(window, { ...start, clientX: 410, clientY: 280 });
    fireEvent.pointerUp(window, { ...start, clientX: 430, clientY: 300 });
    expect(node.style.transform).toBe('translate(320px, 240px)');
    expect(persist).toHaveBeenCalledExactlyOnceWith(storageKey,
      JSON.stringify({ '合成流程': { '待设计': { x: 320, y: 240 } } }));
    runFrame();
    expect(node.style.transform).toBe('translate(320px, 240px)');
  });

  it.each(['pointercancel', 'blur', 'escape'])('%s 取消拖动并保留上次确定位置', async (mode) => {
    const { node, handle } = await openCanvas();
    runFrame();
    fireEvent.pointerDown(handle, start);
    fireEvent.pointerMove(window, { ...start, clientX: 350, clientY: 260 });
    runFrame();
    expect(node.style.transform).toBe('translate(240px, 200px)');

    if (mode === 'pointercancel') fireEvent.pointerCancel(window, start);
    else if (mode === 'blur') fireEvent(window, new Event('blur'));
    else fireEvent.keyDown(window, { key: 'Escape' });
    runFrame();
    expect(node.style.transform).toBe('translate(80px, 80px)');
    expect(persist).not.toHaveBeenCalled();

    fireEvent.pointerMove(window, { ...start, clientX: 500, clientY: 320 });
    runFrame();
    expect(node.style.transform).toBe('translate(80px, 80px)');
  });

  it('触屏连接按真实落点识别目标节点，原节点被捕获也不会误判', async () => {
    const { canvas, node } = await openCanvas();
    const from = screen.getByRole('button', { name: '从待设计创建流转' });
    const target = screen.getByText('设计中').closest('article') as HTMLElement;
    const hitTest = vi.spyOn(document, 'elementFromPoint').mockReturnValue(target);
    const touch = { ...start, pointerType: 'touch', clientX: 380, clientY: 170 };

    fireEvent.pointerDown(from, touch);
    fireEvent.pointerMove(window, { ...touch, clientX: 490, clientY: 180 });
    runFrame();
    expect(canvas.querySelector('.sw-workflow-edge.is-pending')).toBeInTheDocument();
    fireEvent.pointerUp(node, { ...touch, clientX: 500, clientY: 200 });

    expect(hitTest).toHaveBeenCalledWith(500, 200);
    const dialog = await screen.findByRole('dialog', { name: '新增流转规则' });
    await waitFor(() => {
      // 弹层与画布共用测试的帧队列，推进弹层的准备和入场步骤。
      runFrame();
      expect(dialog).toBeVisible();
    });
    expect(canvas.querySelector('.sw-workflow-edge.is-pending')).not.toBeInTheDocument();
    expect(api.createWorkflowConfig).not.toHaveBeenCalled();
    expect(persist).not.toHaveBeenCalled();
  });
});
