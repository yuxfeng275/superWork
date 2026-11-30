import { describe, expect, it } from 'vitest';
import { formatShanghaiDate } from './format';

describe('formatShanghaiDate', () => {
  it('UTC 设备在上海早晨仍取上海业务日', () => {
    // UTC 仍是 9/1 晚上，上海已经是 9/2 早晨；工作台不能请求 9/1 的交接结果。
    expect(formatShanghaiDate(new Date('2026-09-01T23:30:00Z'))).toBe('2026-09-02');
  });

  it('同一 UTC 日的上海上午与下午保持同一业务日', () => {
    expect(formatShanghaiDate(new Date('2026-09-02T00:30:00Z'))).toBe('2026-09-02');
    expect(formatShanghaiDate(new Date('2026-09-02T08:30:00Z'))).toBe('2026-09-02');
  });
});
