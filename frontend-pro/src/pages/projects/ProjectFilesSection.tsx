import { DownloadOutlined, UploadOutlined } from '@ant-design/icons';
import { Button, List, message, Space, Upload } from 'antd';
import { useCallback, useEffect, useState } from 'react';
import { type AiFileRow, superworkApi } from '@/services/superwork/api';

const formatBytes = (size?: number | null) => {
  if (!size || size <= 0) return '0 B';
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  return `${(size / (1024 * 1024)).toFixed(1)} MB`;
};

const formatTime = (value?: string | null) =>
  value ? value.replace('T', ' ').slice(0, 19) : '';

/**
 * 项目详情抽屉里的「项目文件空间」区块：查看、上传与下载本项目统一文件（/api/ai-files）。
 */
export default function ProjectFilesSection({
  projectId,
}: {
  projectId: number;
}) {
  const [files, setFiles] = useState<AiFileRow[]>([]);
  const [loading, setLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [downloadingId, setDownloadingId] = useState<number | null>(null);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const data = await superworkApi.listProjectFiles(projectId, 30);
      setFiles(Array.isArray(data) ? data : []);
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '加载项目文件失败，请稍后重试',
      );
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    void load();
  }, [load]);

  const handleUpload = async (file: File) => {
    setUploading(true);
    try {
      const res = await superworkApi.uploadProjectFile(projectId, file, 'UPLOAD');
      message.success(
        res.deduped ? `已复用同内容文件「${res.filename}」` : `已上传「${res.filename}」`,
      );
      await load();
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '文件上传失败，请稍后重试',
      );
    } finally {
      setUploading(false);
    }
    return false;
  };

  const handleDownload = async (item: AiFileRow) => {
    setDownloadingId(item.id);
    try {
      const token = localStorage.getItem('token');
      const headers = new Headers();
      if (token) headers.set('Authorization', `Bearer ${token}`);
      const resp = await fetch(`/api/ai-files/${item.id}/content`, { headers });
      if (!resp.ok) {
        throw new Error(`下载失败（${resp.status}）`);
      }
      const blob = await resp.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = item.filename || `file-${item.id}`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '文件下载失败，请稍后重试',
      );
    } finally {
      setDownloadingId(null);
    }
  };

  return (
    <div>
      <Space style={{ marginBottom: 12 }}>
        <Upload
          showUploadList={false}
          beforeUpload={(file) => {
            void handleUpload(file);
            return false;
          }}
        >
          <Button icon={<UploadOutlined />} loading={uploading}>
            上传文件
          </Button>
        </Upload>
      </Space>
      <List
        size="small"
        loading={loading}
        locale={{ emptyText: '暂无项目文件' }}
        dataSource={files}
        renderItem={(item) => (
          <List.Item
            actions={[
              <Button
                key="download"
                type="link"
                size="small"
                icon={<DownloadOutlined />}
                loading={downloadingId === item.id}
                onClick={() => void handleDownload(item)}
              >
                下载
              </Button>,
            ]}
          >
            <List.Item.Meta
              title={item.filename}
              description={[
                formatBytes(item.sizeBytes),
                item.source || 'UPLOAD',
                formatTime(item.createdAt),
              ]
                .filter(Boolean)
                .join(' · ')}
            />
          </List.Item>
        )}
      />
    </div>
  );
}
