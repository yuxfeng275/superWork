import { beforeEach, describe, expect, it, vi } from 'vitest';
import { briefReturnFromState, rememberBriefReturn, returnFromBrief } from './briefReturn';

const history = vi.hoisted(() => ({
  location: { state: undefined as unknown },
  go: vi.fn(),
  push: vi.fn(),
  replace: vi.fn(),
}));
vi.mock('@umijs/max', () => ({ history }));

const position = { sourceKey: 'workbench-source', itemKey: '14-37-1', actionKey: '27', top: 90 };

beforeEach(() => {
  vi.clearAllMocks();
  sessionStorage.clear();
  history.location.state = undefined;
});

describe('晨报站内详情回程', () => {
  it.each(['/meetings', '/quotations', '/requirements'] as const)('%s 详情按来源历史回晨报，直访回模块',
    (fallback) => {
      history.location.state = rememberBriefReturn(position);
      returnFromBrief(fallback);
      expect(history.go).toHaveBeenCalledExactlyOnceWith(-1);
      expect(history.push).not.toHaveBeenCalled();

      history.location.state = undefined;
      returnFromBrief(fallback);
      expect(history.push).toHaveBeenCalledExactlyOnceWith(fallback);
    });

  it('缺少历史记录时只允许经过固定的工作台地址返回', () => {
    const state = rememberBriefReturn(position);
    sessionStorage.clear();
    history.location.state = state;
    returnFromBrief('/quotations');

    expect(history.replace).toHaveBeenCalledExactlyOnceWith('/workbench', state);
    expect(briefReturnFromState({ briefReturn: { ...position, sourceKey: 'https://invalid' } })).toBeUndefined();
  });
});
