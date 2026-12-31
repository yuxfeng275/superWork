import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { KbDocument, KbHealth, KbHit } from '@/services/superwork/api';
import KnowledgePage from './index';

const mocks = vi.hoisted(() => ({
  getKnowledgeDocuments: vi.fn(),
  getKnowledgeHealth: vi.fn(),
  searchKnowledge: vi.fn(),
  deleteKnowledgeDocument: vi.fn(),
  setKnowledgeDocumentEnabled: vi.fn(),
  createKnowledgeDocument: vi.fn(),
  importKnowledgeFromYuque: vi.fn(),
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/services/superwork/api')>()),
  superworkApi: mocks,
}));

const sampleDocs: KbDocument[] = [
  {
    id: 1,
    title: '会员通交付说明',
    sourceType: 'MANUAL',
    scopeType: 'COMPANY',
    enabled: 1,
    updatedAt: '2026-12-30T10:15:00',
  },
];

const sampleHealth: KbHealth = {
  total: 12,
  enabled: 9,
  disabled: 3,
  duplicates: 1,
  stale: 2,
  staleDays: 90,
  lastUpdatedAt: '2026-12-30T10:15:00',
  sources: [
    { sourceType: 'MANUAL', total: 5, enabled: 4, disabled: 1, stale: 1 },
    { sourceType: 'YUQUE', total: 7, enabled: 5, disabled: 2, stale: 1 },
  ],
};

const sampleHits: KbHit[] = [
  {
    id: 10,
    documentId: 1,
    documentTitle: '会员通交付说明',
    heading: '交付周期',
    content: '标准交付周期为四周。',
    score: 1.2345,
  },
];

beforeEach(() => {
  vi.resetAllMocks();
  mocks.getKnowledgeDocuments.mockResolvedValue(sampleDocs);
  mocks.getKnowledgeHealth.mockResolvedValue(sampleHealth);
  mocks.searchKnowledge.mockResolvedValue(sampleHits);
});

afterEach(cleanup);

describe('知识库页面', () => {
  it('渲染标准页头、四张统计卡（保留完整健康信息）、文档列表与检索预览', async () => {
    const { container } = render(<KnowledgePage />);

    expect(container.querySelector('.sw-page.sw-knowledge')).not.toBeNull();
    expect(container.querySelector('.sw-page-header')).not.toBeNull();
    expect(screen.getByRole('heading', { level: 2, name: '知识库' })).toBeVisible();
    expect(screen.getByRole('button', { name: /刷\s*新/ })).toBeVisible();
    expect(screen.getByRole('button', { name: /语雀导入/ })).toBeVisible();
    expect(screen.getByRole('button', { name: /新增文档/ })).toBeVisible();
    expect(container.querySelectorAll('.sw-stat-card')).toHaveLength(4);

    expect(await screen.findByText('会员通交付说明')).toBeVisible();
    expect(screen.getByText('文档总数')).toBeVisible();
    expect(screen.getByText('12')).toBeVisible();
    expect(screen.getByText('最近更新 2026-12-30 10:15')).toBeVisible();
    expect(screen.getByText('启用中')).toBeVisible();
    expect(screen.getByText('9')).toBeVisible();
    expect(screen.getByText('停用')).toBeVisible();
    expect(screen.getByText('3')).toBeVisible();
    expect(screen.getByText('重复 / 过期')).toBeVisible();
    expect(screen.getByText('1 / 2')).toBeVisible();
    expect(screen.getByText('重复 1 组 · 超过 90 天未更新 2')).toBeVisible();
    expect(screen.getByText('手工录入 4/5')).toBeVisible();
    expect(screen.getByText('语雀 5/7')).toBeVisible();

    fireEvent.change(screen.getByPlaceholderText(/输入关键词/), {
      target: { value: '会员通' },
    });
    fireEvent.click(screen.getByRole('button', { name: /检\s*索/ }));
    await waitFor(() =>
      expect(mocks.searchKnowledge).toHaveBeenCalledWith('会员通', 5),
    );
    expect(await screen.findByText('标准交付周期为四周。')).toBeVisible();
  });
});
