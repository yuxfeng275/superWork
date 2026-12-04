import { afterEach, describe, expect, it, vi } from 'vitest';
import { preferredScrollBehavior, reducedMotionQuery } from './motion';

afterEach(() => vi.restoreAllMocks());

describe('scripted scroll motion', () => {
  it('reads the current system preference each time an action runs', () => {
    let reduce = true;
    const match = vi.spyOn(window, 'matchMedia').mockImplementation(
      (media) => ({ media, matches: reduce }) as MediaQueryList,
    );

    expect(preferredScrollBehavior()).toBe('instant');
    reduce = false;
    expect(preferredScrollBehavior()).toBe('smooth');
    expect(match).toHaveBeenCalledWith(reducedMotionQuery);
  });
});
