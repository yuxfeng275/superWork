import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Quotation, QuotationPricingResult } from '@/services/superwork/api';
import QuotationEditor from './QuotationEditor';

const api = vi.hoisted(() => ({
  route: { id: '7' },
  getQuotationDetail: vi.fn(),
  previewQuotation: vi.fn(),
  updateQuotation: vi.fn(),
}));
vi.mock('@umijs/max', () => ({
  history: { push: vi.fn() },
  useParams: () => api.route,
}));
vi.mock('@/services/superwork/api', () => ({ superworkApi: api }));

const quote = (id: number): Quotation => ({
  id, quotationNo: `合成报价 ${id}`, policyId: 2, customerName: '合成客户',
  status: 'DRAFT', quoteDate: '2026-12-05', taxMode: 'EXCLUDED',
  lineItems: [{ id: id + 100, quotationId: id, policyItemId: 1, section: '产品',
    itemName: '合成项', isSelected: 1, quantity: 1, discountRate: 1, sortOrder: 0 }],
});
const pricing = (quantity: number, total: number): QuotationPricingResult => ({
  lineItems: [{ ...quote(7).lineItems![0], quantity, subtotalInclTax: total }],
  firstYearTotalInclTax: total, discountOverride: false, violations: [],
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => { resolve = done; });
  return { promise, resolve };
}
const editor = () => <ConfigProvider theme={{ token: { motion: false } }}><QuotationEditor /></ConfigProvider>;

beforeEach(() => {
  vi.resetAllMocks();
  api.route.id = '7';
  api.getQuotationDetail.mockImplementation(async (id: number) => quote(id));
  api.updateQuotation.mockResolvedValue(quote(7));
});
afterEach(cleanup);

describe('报价试算只用于发起它的明细草稿', () => {
  it('旧结果最后返回时保留第二次输入和金额，保存也使用第二次输入', async () => {
    const old = deferred<QuotationPricingResult>();
    const latest = deferred<QuotationPricingResult>();
    api.previewQuotation.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise);
    render(editor());
    const quantity = await screen.findByRole('spinbutton', { name: '合成项数量' });
    const recalculate = screen.getByRole('button', { name: '重新试算' });
    fireEvent.change(quantity, { target: { value: '2' } });
    fireEvent.click(recalculate);
    fireEvent.change(quantity, { target: { value: '3' } });
    fireEvent.click(recalculate);

    expect(api.previewQuotation.mock.calls.map(([payload]) =>
      [payload.quotationId, payload.lineItemOverrides[0].quantity])).toEqual([[7, 2], [7, 3]]);
    await act(async () => latest.resolve(pricing(3, 300)));
    const summary = screen.getByText('报价汇总').closest('.ant-card') as HTMLElement;
    expect(within(summary).getByText('¥ 300.00')).toBeVisible();
    await act(async () => old.resolve(pricing(2, 200)));
    expect(Number(quantity.getAttribute('aria-valuenow'))).toBe(3);
    expect(within(summary).getByText('¥ 300.00')).toBeVisible();
    expect(within(summary).queryByText('¥ 200.00')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() => expect(api.updateQuotation).toHaveBeenCalledExactlyOnceWith(7, expect.objectContaining({
      lineItemOverrides: [expect.objectContaining({ lineItemId: 107, quantity: 3 })],
    })));
  });

  it('尚未再次试算的后续修改和换报价都不会被旧应答套回', async () => {
    const old = deferred<QuotationPricingResult>();
    const otherOld = deferred<QuotationPricingResult>();
    api.previewQuotation.mockReturnValueOnce(old.promise).mockReturnValueOnce(otherOld.promise);
    const view = render(editor());
    const quantity = await screen.findByRole('spinbutton', { name: '合成项数量' });
    fireEvent.click(screen.getByRole('button', { name: '重新试算' }));
    fireEvent.change(quantity, { target: { value: '4' } });
    await act(async () => old.resolve(pricing(1, 111)));

    expect(Number(quantity.getAttribute('aria-valuenow'))).toBe(4);
    expect(screen.getByText('明细已修改，请重新试算查看金额。')).toBeVisible();
    expect(screen.queryByText('¥ 111.00')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '重新试算' }));
    api.route.id = '8';
    view.rerender(editor());
    expect(await screen.findByRole('heading', { name: '合成报价 8' })).toBeVisible();
    await act(async () => otherOld.resolve(pricing(4, 444)));

    expect(Number(screen.getByRole('spinbutton', { name: '合成项数量' }).getAttribute('aria-valuenow'))).toBe(1);
    expect(screen.queryByText('¥ 444.00')).not.toBeInTheDocument();
  });

  it('保存请求中暂不可修改有效期，回执结束后恢复原控件', async () => {
    const saved = deferred<Quotation>();
    api.updateQuotation.mockReturnValueOnce(saved.promise);
    render(editor());
    const validity = await screen.findByRole('combobox', { name: '有效期' });
    expect(validity).toBeEnabled();
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));

    expect(validity).toBeDisabled();
    expect(api.updateQuotation).toHaveBeenCalledTimes(1);
    await act(async () => saved.resolve(quote(7)));
    await waitFor(() => expect(screen.getByRole('combobox', { name: '有效期' })).toBeEnabled());
  });

});
