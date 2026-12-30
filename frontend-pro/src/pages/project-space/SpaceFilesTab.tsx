import { DownloadOutlined, UploadOutlined } from '@ant-design/icons';
import { Button, message, Spin } from 'antd';
import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  projectSpaceApi,
  type SpaceFileItem,
} from '@/services/superwork/projectSpaceApi';
import styles from './style.less';

interface SpaceFilesTabProps {
  projectId: number;
  canWrite: boolean;
  onMutated?: () => void;
}

const formatSize = (bytes?: number | null) => {
  if (!bytes || bytes <= 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};

const SpaceFilesTab: React.FC<SpaceFilesTabProps> = ({
  projectId,
  canWrite,
  onMutated,
}) => {
  const [loading, setLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [files, setFiles] = useState<SpaceFileItem[]>([]);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const requestSeqRef = useRef(0);
  const abortRef = useRef<AbortController | null>(null);

  const loadFiles = useCallback(() => {
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    const { signal } = controller;
    const seq = ++requestSeqRef.current;

    setLoading(true);
    projectSpaceApi
      .listFiles(projectId, 50, signal)
      .then((rows) => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          setFiles(rows || []);
        }
      })
      .catch((err) => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          message.error(err instanceof Error ? err.message : '加载文件库失败');
        }
      })
      .finally(() => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          setLoading(false);
        }
      });
    return () => controller.abort();
  }, [projectId]);

  useEffect(() => {
    setFiles([]);
    return loadFiles();
  }, [loadFiles]);

  const handleFilePicked = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    setUploading(true);
    try {
      await projectSpaceApi.uploadSpaceFile(projectId, file);
      message.success(`已上传 ${file.name}`);
      loadFiles();
      onMutated?.();
    } catch (err) {
      message.error(err instanceof Error ? err.message : '上传文件失败');
    } finally {
      setUploading(false);
    }
  };

  const handleDownload = async (item: SpaceFileItem) => {
    try {
      await projectSpaceApi.downloadFile(item.id, item.filename);
    } catch (err) {
      message.error(err instanceof Error ? err.message : '下载失败');
    }
  };

  return (
    <div className={styles.card}>
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: 14,
        }}
      >
        <h3 className={styles.sectionTitle} style={{ margin: 0 }}>
          项目文件库（{files.length}）
        </h3>
        {canWrite && (
          <>
            <input
              ref={fileInputRef}
              type="file"
              style={{ display: 'none' }}
              aria-label="选择上传到文件库的文件"
              onChange={handleFilePicked}
            />
            <Button
              type="primary"
              icon={<UploadOutlined />}
              loading={uploading}
              onClick={() => fileInputRef.current?.click()}
            >
              上传文件
            </Button>
          </>
        )}
      </div>

      <Spin spinning={loading}>
        {files.length === 0 ? (
          <div className={styles.emptyHint}>
            该项目空间暂无可见文件{canWrite ? '，点击右上角即可上传' : ''}
          </div>
        ) : (
          files.map((file) => (
            <div
              key={file.id}
              className={styles.listRow}
              style={{ cursor: 'default', alignItems: 'center' }}
            >
              <div style={{ minWidth: 0, flex: 1 }}>
                <div className={styles.rowTitle}>{file.filename}</div>
                <div className={styles.rowMeta}>
                  <span>{formatSize(file.sizeBytes)}</span>
                  {file.source && <span>来源：{file.source}</span>}
                  {file.createdAt && <span>{file.createdAt.slice(0, 16)}</span>}
                </div>
              </div>
              <Button
                size="small"
                icon={<DownloadOutlined />}
                onClick={() => handleDownload(file)}
              >
                下载
              </Button>
            </div>
          ))
        )}
      </Spin>
    </div>
  );
};

export default SpaceFilesTab;
