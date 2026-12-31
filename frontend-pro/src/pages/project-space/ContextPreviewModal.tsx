import { EyeOutlined, LockOutlined } from '@ant-design/icons';
import { Alert, Button, Modal, Progress, Spin } from 'antd';
import React, { useCallback, useEffect, useState } from 'react';
import {
  type ContextPreviewResult,
  projectSpaceApi,
} from '@/services/superwork/projectSpaceApi';
import styles from './style.less';

interface ContextPreviewModalProps {
  open: boolean;
  projectId: number | null;
  projectName?: string;
  onClose: () => void;
}

const formatBytes = (bytes?: number | null) => {
  if (!bytes || bytes <= 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};

const ContextPreviewModal: React.FC<ContextPreviewModalProps> = ({
  open,
  projectId,
  projectName,
  onClose,
}) => {
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [data, setData] = useState<ContextPreviewResult | null>(null);
  const [retrySeed, setRetrySeed] = useState(0);

  const handleRetry = useCallback(() => {
    setRetrySeed((n) => n + 1);
  }, []);

  useEffect(() => {
    setData(null);
    setError(null);
  }, [projectId]);

  useEffect(() => {
    if (!open || !projectId) return;
    const controller = new AbortController();
    setLoading(true);
    setError(null);
    setData(null);
    projectSpaceApi
      .getContextPreview(projectId, controller.signal)
      .then((res) => {
        if (!controller.signal.aborted) setData(res);
      })
      .catch((err) => {
        if (!controller.signal.aborted) {
          setError(err instanceof Error ? err.message : '加载预览失败');
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [open, projectId, retrySeed]);

  const percent =
    data && data.maxChars > 0
      ? Math.min(100, Math.round((data.usedChars / data.maxChars) * 100))
      : 0;

  return (
    <Modal
      open={open}
      onCancel={onClose}
      footer={null}
      width="min(720px, 96vw)"
      rootClassName={styles.psPortal}
      title={
        <span>
          <EyeOutlined style={{ marginRight: 8, color: 'var(--sw-primary)' }} />
          AI 可见上下文脱敏预览{projectName ? ` · ${projectName}` : ''}
        </span>
      }
      destroyOnHidden
    >
      {loading && (
        <div style={{ padding: '40px 0', textAlign: 'center' }}>
          <Spin tip="正在按共享红线计算上下文范围..." />
        </div>
      )}

      {!loading && error && (
        <Alert
          type="error"
          message={error}
          showIcon
          action={
            <Button size="small" onClick={handleRetry}>
              重试
            </Button>
          }
        />
      )}

      {!loading && !error && data && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          <div>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                fontSize: 13,
                marginBottom: 4,
              }}
            >
              <span>字符预算使用</span>
              <span>
                {data.usedChars.toLocaleString()} /{' '}
                {data.maxChars.toLocaleString()} 字符（{percent}%）
              </span>
            </div>
            <Progress
              percent={percent}
              showInfo={false}
              strokeColor="var(--sw-primary)"
            />
            <div className={styles.rowMeta} style={{ marginTop: 4 }}>
              {data.summary}
            </div>
          </div>

          {(data.blockedFactCount > 0 || data.blockedFileCount > 0) && (
            <Alert
              type="info"
              showIcon
              icon={<LockOutlined />}
              message={`已按隐私红线拦截 ${data.blockedFactCount} 条受限事实、${data.blockedFileCount} 份受限文件`}
              description="仅个人可见（OWNER）或公司内部（PRIVATE_COMPANY）资料不会进入 AI 共享上下文，此处仅展示脱敏拦截计数。"
            />
          )}

          <div>
            <h4 className={styles.sectionTitle}>
              已纳入共享事实（{data.includedFacts.length}）
            </h4>
            {data.includedFacts.length === 0 ? (
              <div className={styles.emptyHint}>暂无可共享的近期项目事实</div>
            ) : (
              <div style={{ maxHeight: 240, overflowY: 'auto' }}>
                {data.includedFacts.map((item) => (
                  <div
                    key={item.id}
                    className={styles.listRow}
                    style={{ cursor: 'default' }}
                  >
                    <div style={{ minWidth: 0 }}>
                      <div className={styles.rowTitle}>
                        <span
                          style={{
                            color: 'var(--sw-primary)',
                            marginRight: 6,
                          }}
                        >
                          [fact:{item.id}]
                        </span>
                        {item.title || '无标题事实'}
                      </div>
                      {item.bodyPreview && (
                        <div className={styles.rowDigest}>
                          {item.bodyPreview}
                        </div>
                      )}
                      <div className={styles.rowMeta}>
                        <span>{item.sourceType || 'FACT'}</span>
                        {(item.occurredAt || item.createdAt) && (
                          <span>
                            {(item.occurredAt || item.createdAt || '').slice(
                              0,
                              16,
                            )}
                          </span>
                        )}
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>

          <div>
            <h4 className={styles.sectionTitle}>
              已纳入共享文件（{data.includedFiles.length}）
            </h4>
            {data.includedFiles.length === 0 ? (
              <div className={styles.emptyHint}>暂无可共享的项目文件</div>
            ) : (
              <div style={{ maxHeight: 160, overflowY: 'auto' }}>
                {data.includedFiles.map((file) => (
                  <div
                    key={file.id}
                    className={styles.listRow}
                    style={{ cursor: 'default', padding: '10px 12px' }}
                  >
                    <div className={styles.rowTitle}>
                      <span
                        style={{
                          color: 'var(--sw-primary)',
                          marginRight: 6,
                        }}
                      >
                        [file:{file.id}]
                      </span>
                      {file.fileName || '未命名文件'}
                    </div>
                    <span className={styles.rowMeta} style={{ marginTop: 0 }}>
                      {formatBytes(file.fileSize)}
                    </span>
                  </div>
                ))}
              </div>
            )}
          </div>
        </div>
      )}
    </Modal>
  );
};

export default ContextPreviewModal;
