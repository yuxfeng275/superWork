import {
  BranchesOutlined,
  DeleteOutlined,
  PlusOutlined,
} from '@ant-design/icons';
import { history } from '@umijs/max';
import {
  Button,
  Collapse,
  Form,
  Input,
  Modal,
  message,
  Popconfirm,
  Select,
  Space,
  Spin,
  Switch,
} from 'antd';
import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  projectSpaceApi,
  type SpaceGitRepoItem,
  type SpaceMemberItem,
} from '@/services/superwork/projectSpaceApi';
import styles from './style.less';

interface SpaceReposAndMembersTabProps {
  mode: 'repos' | 'members';
  projectId: number;
  managerId?: number | null;
  canManageRepos: boolean;
  members: SpaceMemberItem[];
  onMutated?: () => void;
}

const AGENT_OPTIONS = [
  { value: 'loopforge', label: 'loopforge' },
  { value: 'claude-code', label: 'claude-code' },
  { value: 'codex', label: 'codex' },
  { value: 'dsh', label: 'dsh' },
  { value: 'command', label: 'command' },
];

const normalizeOptionalText = (value?: string | null): string | null => {
  const trimmed = (value ?? '').trim();
  return trimmed ? trimmed : null;
};

const isLoopforgeMapped = (repo: SpaceGitRepoItem): boolean =>
  Boolean(
    repo.loopforgeProjectId?.trim() && repo.loopforgeRepositoryId?.trim(),
  );

const SpaceReposAndMembersTab: React.FC<SpaceReposAndMembersTabProps> = ({
  mode,
  projectId,
  managerId,
  canManageRepos,
  members,
  onMutated,
}) => {
  const [loading, setLoading] = useState(false);
  const [repos, setRepos] = useState<SpaceGitRepoItem[]>([]);
  const [modalOpen, setModalOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [editingRepo, setEditingRepo] = useState<SpaceGitRepoItem | null>(null);
  const [form] = Form.useForm();
  const requestSeqRef = useRef(0);
  const abortRef = useRef<AbortController | null>(null);

  const loadRepos = useCallback(() => {
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    const { signal } = controller;
    const seq = ++requestSeqRef.current;

    setLoading(true);
    projectSpaceApi
      .listGitRepos(projectId, signal)
      .then((rows) => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          setRepos(rows || []);
        }
      })
      .catch((err) => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          message.error(err instanceof Error ? err.message : '加载代码仓失败');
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
    setRepos([]);
    if (mode !== 'repos') return;
    return loadRepos();
  }, [mode, loadRepos]);

  const openModal = (repo?: SpaceGitRepoItem) => {
    setEditingRepo(repo || null);
    form.setFieldsValue({
      name: repo?.name || '',
      repoUrl: repo?.repoUrl || '',
      defaultBranch: repo?.defaultBranch || 'main',
      workDir: repo?.workDir || '',
      agent: repo?.agent || 'loopforge',
      credentialRef: repo?.credentialRef || '',
      loopforgeProjectId: repo?.loopforgeProjectId || '',
      loopforgeRepositoryId: repo?.loopforgeRepositoryId || '',
      loopforgeWorkflowId: repo?.loopforgeWorkflowId || '',
      enabled: repo ? repo.enabled !== 0 : true,
    });
    setModalOpen(true);
  };

  const handleSaveRepo = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);
      await projectSpaceApi.saveGitRepo(projectId, {
        id: editingRepo?.id,
        name: values.name,
        repoUrl: values.repoUrl,
        defaultBranch: values.defaultBranch,
        workDir: values.workDir,
        agent: values.agent,
        credentialRef: values.credentialRef,
        enabled: values.enabled,
        loopforgeProjectId: normalizeOptionalText(values.loopforgeProjectId),
        loopforgeRepositoryId: normalizeOptionalText(
          values.loopforgeRepositoryId,
        ),
        loopforgeWorkflowId: normalizeOptionalText(values.loopforgeWorkflowId),
      });
      message.success(editingRepo ? '仓库配置已更新' : '已绑定代码仓');
      setModalOpen(false);
      loadRepos();
      onMutated?.();
    } catch (err) {
      if (err instanceof Error && err.message) {
        message.error(err.message);
      }
    } finally {
      setSaving(false);
    }
  };

  const handleDeleteRepo = async (repoId: number) => {
    try {
      await projectSpaceApi.deleteGitRepo(projectId, repoId);
      message.success('已解绑代码仓');
      loadRepos();
      onMutated?.();
    } catch (err) {
      message.error(err instanceof Error ? err.message : '解绑失败');
    }
  };

  if (mode === 'members') {
    return (
      <div className={styles.card}>
        <h3 className={styles.sectionTitle}>
          团队成员与真实权限（{members.length}）
        </h3>
        {members.length === 0 ? (
          <div className={styles.emptyHint}>暂无已登记的项目成员</div>
        ) : (
          members.map((member) => {
            const isMgr =
              managerId !== null &&
              managerId !== undefined &&
              member.userId === managerId;
            return (
              <div
                key={member.id}
                className={styles.listRow}
                style={{ cursor: 'default', alignItems: 'center' }}
              >
                <div>
                  <div className={styles.rowTitle}>
                    {member.realName ||
                      member.username ||
                      `用户 #${member.userId}`}
                  </div>
                  <div className={styles.rowMeta}>
                    <span>{member.role || '项目成员'}</span>
                    <span>
                      {isMgr
                        ? '项目负责人 · 可读写 / 管理可见性'
                        : '项目成员 · 可读写事实与上传文件'}
                    </span>
                  </div>
                </div>
              </div>
            );
          })
        )}
      </div>
    );
  }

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
          已绑定代码仓（{repos.length}）
        </h3>
        <Space>
          <Button type="link" onClick={() => history.push('/ai-runs')}>
            运行记录
          </Button>
          <Button
            icon={<BranchesOutlined />}
            onClick={() =>
              history.push(`/delivery?projectId=${projectId}&new=1`)
            }
          >
            发起交付事项
          </Button>
          {canManageRepos && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => openModal()}
            >
              绑定代码仓
            </Button>
          )}
        </Space>
      </div>

      <Spin spinning={loading}>
        {repos.length === 0 ? (
          <div className={styles.emptyHint}>当前项目尚未绑定 HTTPS 代码仓</div>
        ) : (
          repos.map((repo) => (
            <div
              key={repo.id}
              className={styles.listRow}
              style={{ cursor: 'default', alignItems: 'center' }}
            >
              <div style={{ minWidth: 0, flex: 1 }}>
                <div className={styles.rowTitle}>
                  <span
                    className={`${styles.dot} ${repo.enabled === 0 ? styles.dotMuted : styles.dotOk}`}
                    style={{ marginRight: 8 }}
                  />
                  {repo.name}
                </div>
                <div className={styles.rowMeta}>
                  <span>{repo.repoUrl}</span>
                  <span>分支：{repo.defaultBranch || 'main'}</span>
                  <span>执行器：{repo.agent || 'dsh'}</span>
                  {repo.workDir && <span>目录：{repo.workDir}</span>}
                  <span>
                    {isLoopforgeMapped(repo)
                      ? 'LoopForge：已映射'
                      : 'LoopForge：未映射'}
                  </span>
                </div>
              </div>
              {canManageRepos && (
                <Space>
                  <Button size="small" onClick={() => openModal(repo)}>
                    编辑
                  </Button>
                  <Popconfirm
                    title="确认解绑该代码仓？"
                    onConfirm={() => handleDeleteRepo(repo.id)}
                  >
                    <Button size="small" danger icon={<DeleteOutlined />}>
                      解绑
                    </Button>
                  </Popconfirm>
                </Space>
              )}
            </div>
          ))
        )}
      </Spin>

      <Modal
        open={modalOpen}
        onCancel={() => setModalOpen(false)}
        title={editingRepo ? '编辑代码仓' : '绑定代码仓'}
        okText="保存"
        cancelText="取消"
        confirmLoading={saving}
        onOk={handleSaveRepo}
        destroyOnClose
      >
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="显示名称">
            <Input placeholder="例如：superWork 主仓" />
          </Form.Item>
          <Form.Item
            name="repoUrl"
            label="HTTPS 仓库地址"
            rules={[{ required: true, message: '请输入 https:// 仓库地址' }]}
          >
            <Input placeholder="https://git.example.com/org/repo.git" />
          </Form.Item>
          <Form.Item name="defaultBranch" label="默认分支">
            <Input placeholder="main" />
          </Form.Item>
          <Form.Item name="workDir" label="允许改动的相对目录（可选）">
            <Input placeholder="留空表示全仓只读或按默认策略" />
          </Form.Item>
          <Form.Item name="agent" label="执行器">
            <Select options={AGENT_OPTIONS} />
          </Form.Item>
          <Form.Item name="credentialRef" label="凭据引用（可选，禁止明文）">
            <Input placeholder="例如：gitlab:superwork" />
          </Form.Item>
          <Collapse
            ghost
            size="small"
            style={{ marginBottom: 12 }}
            items={[
              {
                key: 'loopforge',
                label: 'LoopForge 云端沙箱映射（可选）',
                forceRender: true,
                children: (
                  <>
                    <Form.Item
                      label="LoopForge 项目 ID"
                      name="loopforgeProjectId"
                    >
                      <Input placeholder="如 proj_xxx（选填）" allowClear />
                    </Form.Item>
                    <Form.Item
                      label="LoopForge 仓库 ID"
                      name="loopforgeRepositoryId"
                    >
                      <Input placeholder="如 repo_xxx（选填）" allowClear />
                    </Form.Item>
                    <Form.Item
                      label="LoopForge 工作流 ID"
                      name="loopforgeWorkflowId"
                    >
                      <Input
                        placeholder="如 wf_xxx（选填，留空用默认工作流）"
                        allowClear
                      />
                    </Form.Item>
                  </>
                ),
              },
            ]}
          />
          <Form.Item name="enabled" label="启用" valuePropName="checked">
            <Switch />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default SpaceReposAndMembersTab;
