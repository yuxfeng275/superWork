import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError } from '@/services/superwork/api';
import { type AttachmentReceipts, collectAttachmentReceipts, forgetAttachmentChecks } from './attachmentReceipts';

afterEach(() => {
  forgetAttachmentChecks(8);
  forgetAttachmentChecks(9);
});

describe('会话附件回执', () => {
  it('网络结果未知时保留附件，重复发送不会再上传它或顺带上传其他附件', async () => {
    const previous: AttachmentReceipts = new WeakMap();
    const file = new File(['a'], '未确认.txt');
    const other = new File(['b'], '未上传.txt');
    const upload = vi.fn().mockRejectedValue(new ApiRequestError('synthetic offline', 0));

    await expect(collectAttachmentReceipts(8, [file], previous, upload)).rejects.toThrow('无法确认');
    await expect(collectAttachmentReceipts(8, [other, file], previous, upload)).rejects.toThrow('无法确认');
    expect(upload).toHaveBeenCalledExactlyOnceWith(file);
  });

  it('只复用同会话的同一个 File 已确认回执，不以相同文件名代替文件身份', async () => {
    const cache: AttachmentReceipts = new WeakMap();
    const file = new File(['a'], '附件.txt');
    const anotherFile = new File(['b'], '附件.txt');
    const upload = vi.fn().mockResolvedValueOnce({ id: 1, fileName: file.name })
      .mockResolvedValueOnce({ id: 2, fileName: file.name })
      .mockResolvedValueOnce({ id: 3, fileName: file.name });

    await expect(collectAttachmentReceipts(8, [file], cache, upload)).resolves.toEqual([{ id: 1, fileName: file.name }]);
    await expect(collectAttachmentReceipts(8, [file], cache, upload)).resolves.toEqual([{ id: 1, fileName: file.name }]);
    await expect(collectAttachmentReceipts(8, [anotherFile], cache, upload)).resolves.toEqual([{ id: 2, fileName: file.name }]);
    await expect(collectAttachmentReceipts(9, [file], new WeakMap(), upload)).resolves.toEqual([{ id: 3, fileName: file.name }]);
    expect(upload.mock.calls).toEqual([[file], [anotherFile], [file]]);
  });

  it('上传已发出但未得到回执，重载后同会话重新选择同附件仍禁止重复上传', async () => {
    const metadata = { type: 'text/plain', lastModified: 1710000000000 };
    const file = new File(['a'], '不可落盘的原文件名.txt', metadata);
    const abort = new AbortController();
    const upload = vi.fn().mockImplementation(() => {
      const keys = Array.from({ length: sessionStorage.length }, (_, i) => sessionStorage.key(i));
      expect(keys.some((key) => key?.startsWith('sw-ai-pending-attachment:8:'))).toBe(true);
      expect(keys.some((key) => key?.includes(file.name))).toBe(false);
      abort.abort();
      return Promise.reject(new DOMException('synthetic abort', 'AbortError'));
    });
    await expect(collectAttachmentReceipts(8, [file], new WeakMap(), upload, abort.signal))
      .rejects.toMatchObject({ name: 'AbortError' });

    vi.resetModules();
    const reopened = await import('./attachmentReceipts');
    const reselected = new File(['a'], file.name, metadata);
    const different = new File(['other'], '另外的文件.txt', metadata);
    const retry = vi.fn().mockResolvedValue({ id: 19, fileName: different.name });
    try {
      await expect(reopened.collectAttachmentReceipts(8, [different, reselected], new WeakMap(), retry))
        .rejects.toThrow('无法确认');
      expect(retry).not.toHaveBeenCalled();

      await expect(reopened.collectAttachmentReceipts(8, [different], new WeakMap(), retry))
        .resolves.toEqual([{ id: 19, fileName: different.name }]);
      expect(retry).toHaveBeenCalledExactlyOnceWith(different);
    } finally {
      reopened.forgetAttachmentChecks(8);
    }
  });

});
