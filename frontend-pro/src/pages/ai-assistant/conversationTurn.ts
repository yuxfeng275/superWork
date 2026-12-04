type Phase = 'preparing' | 'sent';
type Turn = { owner: string; phase: Phase };

const turns = new Map<number, Turn>();
const listeners = new Set<() => void>();
const keyFor = (sessionId: number) => `sw-ai-pending-turn:${sessionId}`;

function currentTurn(sessionId: number): Turn | undefined {
  try {
    const raw = sessionStorage.getItem(keyFor(sessionId));
    if (raw === 'true') return { owner: '', phase: 'sent' };
    const saved: Turn | undefined = raw ? JSON.parse(raw) : undefined;
    if (saved && typeof saved.owner === 'string' &&
      (saved.phase === 'preparing' || saved.phase === 'sent')) {
      return saved;
    }
  } catch {
    // 同一页面环境中的内存状态仍可阻止重发。
  }
  return turns.get(sessionId);
}

function writeTurn(sessionId: number, turn?: Turn) {
  if (turn) turns.set(sessionId, turn);
  else turns.delete(sessionId);
  try {
    if (turn) sessionStorage.setItem(keyFor(sessionId), JSON.stringify(turn));
    else sessionStorage.removeItem(keyFor(sessionId));
  } catch {
    // 关闭存储时仍在当前浏览器页面环境内保留占用。
  }
  listeners.forEach((listener) => listener());
}

export function watchConversationTurns(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

export function conversationTurnPhase(sessionId: number): Phase | undefined {
  return currentTurn(sessionId)?.phase;
}

export function claimConversationTurn(sessionId: number): string | undefined {
  if (currentTurn(sessionId)) return undefined;
  const owner = Array.from(crypto.getRandomValues(new Uint32Array(4)), (part) => part.toString(16)).join('-');
  writeTurn(sessionId, { owner, phase: 'preparing' });
  return owner;
}

export function markConversationTurnSent(sessionId: number, owner: string): boolean {
  const current = currentTurn(sessionId);
  if (current?.owner !== owner || current.phase !== 'preparing') return false;
  writeTurn(sessionId, { owner, phase: 'sent' });
  return true;
}

export function releaseConversationTurn(sessionId: number, owner: string, phase: Phase) {
  const current = currentTurn(sessionId);
  if (current?.owner === owner && current.phase === phase) writeTurn(sessionId);
}

/** 会话删除已经成功时才直接清理残存标记。 */
export function forgetConversationTurn(sessionId: number) {
  writeTurn(sessionId);
}
