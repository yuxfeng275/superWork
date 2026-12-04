import { describe, expect, it, vi } from 'vitest';
import { ApiRequestError } from '@/services/superwork/api';
import { type AttachmentReceipts, collectAttachmentReceipts } from './attachmentReceipts';

describe('会话附件回执', () => {
  it('网络结果未知时保留附件，重复发送不会再上传它或顺带上传其他附件', async () => {
    const previous: AttachmentReceipts = new WeakMap();
    const file = new File(['a'], '未确认.txt');
    const other = new File(['b'], '未上传.txt');
    const upload = vi.fn().mockRejectedValue(new ApiRequestError('synthetic offline', 0));

    await expect(collectAttachmentReceipts([file], previous, upload)).rejects.toThrow('无法确认');
    await expect(collectAttachmentReceipts([other, file], previous, upload)).rejects.toThrow('无法确认');
    expect(upload).toHaveBeenCalledExactlyOnceWith(file);
  });

  it('只复用同会话的同一个 File 已确认回执，不以相同文件名代替文件身份', async () => {
    const cache: AttachmentReceipts = new WeakMap();
    const file = new File(['a'], '附件.txt');
    const anotherFile = new File(['b'], '附件.txt');
    const upload = vi.fn().mockResolvedValueOnce({ id: 1, fileName: file.name })
      .mockResolvedValueOnce({ id: 2, fileName: file.name })
      .mockResolvedValueOnce({ id: 3, fileName: file.name });

    await expect(collectAttachmentReceipts([file], cache, upload)).resolves.toEqual([{ id: 1, fileName: file.name }]);
    await expect(collectAttachmentReceipts([file], cache, upload)).resolves.toEqual([{ id: 1, fileName: file.name }]);
    await expect(collectAttachmentReceipts([anotherFile], cache, upload)).resolves.toEqual([{ id: 2, fileName: file.name }]);
    await expect(collectAttachmentReceipts([file], new WeakMap(), upload)).resolves.toEqual([{ id: 3, fileName: file.name }]);
    expect(upload.mock.calls).toEqual([[file], [anotherFile], [file]]);
  });
});
