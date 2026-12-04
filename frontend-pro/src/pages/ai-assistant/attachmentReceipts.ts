import { type AiAgentAttachmentItem, ApiRequestError } from '@/services/superwork/api';

type Uploaded = Pick<AiAgentAttachmentItem, 'id' | 'fileName'>;
export type AttachmentReceipts = WeakMap<File, Uploaded>;

const pendingUploads = new Set<string>();
const attachmentScope = (sessionId: number) => `sw-ai-pending-attachment:${sessionId}:`;

function verificationKey(sessionId: number, file: File): string {
  const identity = JSON.stringify([file.name, file.size, file.type, file.lastModified]);
  let hash = 2166136261;
  let second = 0;
  for (let index = 0; index < identity.length; index++) {
    const char = identity.charCodeAt(index);
    hash = Math.imul(hash ^ char, 16777619);
    second = Math.imul(second + char, 65599);
  }
  return `${attachmentScope(sessionId)}${hash >>> 0}-${second >>> 0}`;
}

function needsAttachmentCheck(key: string): boolean {
  try {
    return pendingUploads.has(key) || sessionStorage.getItem(key) === 'true';
  } catch {
    return pendingUploads.has(key);
  }
}

function markAttachmentCheck(key: string, pending: boolean) {
  if (pending) pendingUploads.add(key);
  else pendingUploads.delete(key);
  try {
    if (pending) sessionStorage.setItem(key, 'true');
    else sessionStorage.removeItem(key);
  } catch {
    // 禁用存储时仍能拦截同一页面环境内的重复上传。
  }
}

export function forgetAttachmentChecks(sessionId: number) {
  const scope = attachmentScope(sessionId);
  for (const key of pendingUploads) {
    if (key.startsWith(scope)) pendingUploads.delete(key);
  }
  try {
    for (let index = sessionStorage.length - 1; index >= 0; index--) {
      const key = sessionStorage.key(index);
      if (key?.startsWith(scope)) sessionStorage.removeItem(key);
    }
  } catch {
    // 会话存储不可用时，内存中的会话记录已经移除。
  }
}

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
  sessionId: number,
  files: File[],
  previous: AttachmentReceipts,
  upload: (file: File) => Promise<AiAgentAttachmentItem>,
  signal?: AbortSignal,
): Promise<Uploaded[]> {
  const unknown = files.find((file) =>
    !previous.has(file) && needsAttachmentCheck(verificationKey(sessionId, file)));
  if (unknown) throw unknownUpload(unknown);

  const uploaded: Uploaded[] = [];
  for (const file of files) {
    signal?.throwIfAborted();
    const known = previous.get(file);
    if (known) {
      uploaded.push(known);
      continue;
    }
    const key = verificationKey(sessionId, file);
    if (needsAttachmentCheck(key)) throw unknownUpload(file);
    // 只记摘要来阻断重复上传，不能把摘要命中当作成功回执。
    markAttachmentCheck(key, true);
    try {
      const result = await upload(file);
      signal?.throwIfAborted();
      if (!Number.isSafeInteger(result.id) || result.id <= 0) throw unknownUpload(file);
      const receipt = { id: result.id, fileName: result.fileName || file.name };
      previous.set(file, receipt);
      markAttachmentCheck(key, false);
      uploaded.push(receipt);
    } catch (error) {
      if (signal?.aborted) throw error;
      if (explicitlyRejected(error)) {
        markAttachmentCheck(key, false);
        throw new Error(`「${file.name}」未能上传。文件和消息已保留，请检查附件或移除后再发送。`);
      }
      throw unknownUpload(file);
    }
  }
  return uploaded;
}
