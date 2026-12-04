import { afterEach, describe, expect, it } from 'vitest';
import {
  claimConversationTurn, conversationTurnPhase, forgetConversationTurn,
  markConversationTurnSent, releaseConversationTurn,
} from './conversationTurn';

const sessionId = 83;
afterEach(() => forgetConversationTurn(sessionId));

describe('会话发送占用', () => {
  it('旧所有者迟到回执无法释放已取得的新占用', () => {
    const oldOwner = claimConversationTurn(sessionId);
    expect(oldOwner).toBeTruthy();
    expect(claimConversationTurn(sessionId)).toBeUndefined();
    releaseConversationTurn(sessionId, oldOwner!, 'preparing');

    const newOwner = claimConversationTurn(sessionId);
    expect(newOwner).not.toBe(oldOwner);
    expect(markConversationTurnSent(sessionId, oldOwner!)).toBe(false);
    expect(markConversationTurnSent(sessionId, newOwner!)).toBe(true);
    releaseConversationTurn(sessionId, oldOwner!, 'sent');
    releaseConversationTurn(sessionId, newOwner!, 'preparing');
    expect(conversationTurnPhase(sessionId)).toBe('sent');

    releaseConversationTurn(sessionId, newOwner!, 'sent');
    expect(conversationTurnPhase(sessionId)).toBeUndefined();
  });
});
