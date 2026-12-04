import { history } from '@umijs/max';

type BriefReturnPosition = {
  sourceKey: string;
  itemKey: string;
  actionKey: string;
  top: number;
  capturedAt: number;
};

const MAX_AGE_MS = 30 * 60 * 1000;
const storageKey = (sourceKey: string) => `sw-morning-brief-return:${sourceKey}`;

export function briefFingerprint(content: string) {
  let hash = 2166136261;
  for (let index = 0; index < content.length; index++) {
    hash = Math.imul(hash ^ content.charCodeAt(index), 16777619);
  }
  return String(hash >>> 0);
}

function isBriefReturn(value: unknown): value is BriefReturnPosition {
  if (!value || typeof value !== 'object') return false;
  const state = value as Partial<BriefReturnPosition>;
  return typeof state.sourceKey === 'string' && /^[a-z0-9_-]{1,64}$/i.test(state.sourceKey)
    && typeof state.itemKey === 'string' && /^\d+-\d+-\d+$/.test(state.itemKey)
    && typeof state.actionKey === 'string' && /^\d+$/.test(state.actionKey)
    && typeof state.top === 'number' && Number.isFinite(state.top) && Math.abs(state.top) < 10000
    && typeof state.capturedAt === 'number'
    && Date.now() >= state.capturedAt && Date.now() - state.capturedAt <= MAX_AGE_MS;
}

export function rememberBriefReturn(position: Omit<BriefReturnPosition, 'capturedAt'>) {
  const briefReturn = { ...position, capturedAt: Date.now() };
  try {
    sessionStorage.setItem(storageKey(position.sourceKey), JSON.stringify(briefReturn));
  } catch {
    // 显式返回仍可通过路由状态定位；浏览器禁用会话存储时，浏览器后退不自动定位。
  }
  return { briefReturn };
}

export function briefReturnFromState(state: unknown) {
  if (!state || typeof state !== 'object' || !('briefReturn' in state)) return undefined;
  return isBriefReturn(state.briefReturn) ? state.briefReturn : undefined;
}

export function storedBriefReturn(sourceKey: string) {
  try {
    const raw = sessionStorage.getItem(storageKey(sourceKey));
    const position: unknown = raw ? JSON.parse(raw) : undefined;
    return isBriefReturn(position) && position.sourceKey === sourceKey ? position : undefined;
  } catch {
    return undefined;
  }
}

export function forgetBriefReturn(sourceKey: string) {
  try {
    sessionStorage.removeItem(storageKey(sourceKey));
  } catch {
    // 会话存储不可用时没有可清理的回程状态。
  }
}

export function returnFromBrief(fallback: '/meetings' | '/quotations' | '/requirements') {
  const position = briefReturnFromState(history.location?.state);
  if (!position) {
    history.push(fallback);
    return;
  }
  const source = storedBriefReturn(position.sourceKey);
  if (source?.capturedAt === position.capturedAt
      && source.itemKey === position.itemKey && source.actionKey === position.actionKey) {
    history.go(-1);
  } else {
    history.replace('/workbench', { briefReturn: position });
  }
}
