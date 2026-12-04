import { afterEach, describe, expect, it, vi } from 'vitest';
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

  it('整页重载只清理上一文档尚未发送的准备占用，已提交的仍待核对', async () => {
    const sentSession = sessionId + 1;
    expect(claimConversationTurn(sessionId)).toBeTruthy();
    const sentOwner = claimConversationTurn(sentSession)!;
    expect(markConversationTurnSent(sentSession, sentOwner)).toBe(true);
    expect(conversationTurnPhase(sessionId)).toBe('preparing');
    expect(sessionStorage.getItem(`sw-ai-pending-turn:${sessionId}`)).toBeTruthy();

    vi.resetModules();
    const newDocument = await import('./conversationTurn');
    try {
      expect(newDocument.conversationTurnPhase(sessionId)).toBeUndefined();
      expect(sessionStorage.getItem(`sw-ai-pending-turn:${sessionId}`)).toBeNull();
      expect(newDocument.conversationTurnPhase(sentSession)).toBe('sent');
      expect(newDocument.claimConversationTurn(sentSession)).toBeUndefined();
      expect(newDocument.claimConversationTurn(sessionId)).toBeTruthy();
    } finally {
      newDocument.forgetConversationTurn(sessionId);
      newDocument.forgetConversationTurn(sentSession);
      forgetConversationTurn(sentSession);
    }
  });

});
