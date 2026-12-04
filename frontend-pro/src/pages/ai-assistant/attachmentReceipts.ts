import { type AiAgentAttachmentItem, ApiRequestError } from '@/services/superwork/api';

type Uploaded = Pick<AiAgentAttachmentItem, 'id' | 'fileName'>;
export type AttachmentReceipts = WeakMap<File, Uploaded | 'unknown'>;

const knownRejections = new Set([401, 403, 404, 413, 415, 422]);

function explicitlyRejected(error: unknown): boolean {
  return error instanceof ApiRequestError && (
    knownRejections.has(error.status) ||
    (error.status === 400 && (
      error.message === '请选择要上传的附件' || error.message.startsWith('附件超过大小上限')
    ))
  );
}

const unknownUpload = (file: File) =>
  new Error(`无法确认「${file.name}」是否已上传。文件和消息已保留，可移除此附件后发送。`);

export async function collectAttachmentReceipts(
  files: File[],
  previous: AttachmentReceipts,
  upload: (file: File) => Promise<AiAgentAttachmentItem>,
  signal?: AbortSignal,
): Promise<Uploaded[]> {
  const unknown = files.find((file) => previous.get(file) === 'unknown');
  if (unknown) throw unknownUpload(unknown);

  const uploaded: Uploaded[] = [];
  for (const file of files) {
    signal?.throwIfAborted();
    const known = previous.get(file);
    if (known === 'unknown') throw unknownUpload(file);
    if (known) {
      uploaded.push(known);
      continue;
    }
    try {
      const result = await upload(file);
      signal?.throwIfAborted();
      if (!Number.isSafeInteger(result.id) || result.id <= 0) throw unknownUpload(file);
      const receipt = { id: result.id, fileName: result.fileName || file.name };
      previous.set(file, receipt);
      uploaded.push(receipt);
    } catch (error) {
      if (signal?.aborted) throw error;
      if (explicitlyRejected(error)) {
        throw new Error(`「${file.name}」未能上传。文件和消息已保留，请检查附件或移除后再发送。`);
      }
      previous.set(file, 'unknown');
      throw unknownUpload(file);
    }
  }
  return uploaded;
}
