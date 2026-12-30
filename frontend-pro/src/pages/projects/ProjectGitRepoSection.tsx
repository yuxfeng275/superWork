import { CodeOutlined, PlusOutlined } from '@ant-design/icons';
import { useNavigate } from '@umijs/max';
import {
  Button,
  Checkbox,
  Collapse,
  Form,
  Input,
  List,
  message,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Tag,
} from 'antd';
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  type ProjectGitRepo,
  type ProjectGitRepoSavePayload,
  superworkApi,
} from '@/services/superwork/api';
import {
  AGENT_OPTIONS,
  type GitRepoFormValues,
  normalizeGitRepoForm,
  validateGitRepoForm,
} from './gitRepoForm';

const EMPTY_FORM: GitRepoFormValues = {
  name: undefined,
  repoUrl: undefined,
  defaultBranch: undefined,
  workDir: undefined,
  agent: 'dsh',
  credentialRef: undefined,
  loopforgeProjectId: undefined,
  loopforgeRepositoryId: undefined,
  loopforgeWorkflowId: undefined,
  enabled: true,
};

interface CodeTaskFormValues {
  repoId?: number;
  title?: string;
  goal?: string;
  requirePlanGate?: boolean;
}

const repoTitle = (repo: ProjectGitRepo) => repo.name || repo.repoUrl;

const repoDescription = (repo: ProjectGitRepo) => {
  const parts = [
    repo.repoUrl,
    `分支 ${repo.defaultBranch || 'main'}`,
    `agent ${repo.agent || 'dsh'}`,
  ];
  if (repo.workDir) parts.push(`目录 ${repo.workDir}`);
  if (repo.loopforgeProjectId) parts.push(`LoopForge ${repo.loopforgeProjectId}`);
  return parts.join(' · ');
};

/**
 * 项目详情抽屉里的「代码仓库」区块：查看 / 绑定 / 编辑 / 解绑 HTTPS 仓库，并发起 AI 云端编码。
 */
export default function ProjectGitRepoSection({
  projectId,
  canManage,
}: {
  projectId: number;
  canManage: boolean;
}) {
  const navigate = useNavigate();
  const [repos, setRepos] = useState<ProjectGitRepo[]>([]);
  const [loading, setLoading] = useState(false);
  const [formOpen, setFormOpen] = useState(false);
  const [editingId, setEditingId] = useState<number>();
  const [submitting, setSubmitting] = useState(false);
  const [form] = Form.useForm<GitRepoFormValues>();

  const [codeTaskOpen, setCodeTaskOpen] = useState(false);
  const [codeTaskSubmitting, setCodeTaskSubmitting] = useState(false);
  const [codeTaskForm] = Form.useForm<CodeTaskFormValues>();

  const enabledRepos = useMemo(
    () => repos.filter((repo) => repo.enabled !== 0),
    [repos],
  );

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const data = await superworkApi.listProjectGitRepos(projectId);
      setRepos(data ?? []);
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '加载代码仓库失败，请稍后重试',
      );
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    void load();
  }, [load]);

  const openCreate = () => {
    setEditingId(undefined);
    form.setFieldsValue(EMPTY_FORM);
    setFormOpen(true);
  };

  const openEdit = (repo: ProjectGitRepo) => {
    setEditingId(repo.id);
    form.setFieldsValue({
      name: repo.name,
      repoUrl: repo.repoUrl,
      defaultBranch: repo.defaultBranch,
      workDir: repo.workDir,
      agent: repo.agent || 'dsh',
      credentialRef: repo.credentialRef,
      loopforgeProjectId: repo.loopforgeProjectId ?? undefined,
      loopforgeRepositoryId: repo.loopforgeRepositoryId ?? undefined,
      loopforgeWorkflowId: repo.loopforgeWorkflowId ?? undefined,
      enabled: repo.enabled !== 0,
    });
    setFormOpen(true);
  };

  const submit = async () => {
    const values = form.getFieldsValue(true) as GitRepoFormValues;
    const errors = validateGitRepoForm(values);
    if (errors.length > 0) {
      message.error(errors[0].message);
      return;
    }
    const normalized = normalizeGitRepoForm(values);
    const payload: ProjectGitRepoSavePayload = {
      id: editingId,
      name: normalized.name,
      repoUrl: normalized.repoUrl,
      defaultBranch: normalized.defaultBranch,
      workDir: normalized.workDir,
      agent: normalized.agent,
      credentialRef: normalized.credentialRef,
      loopforgeProjectId: normalized.loopforgeProjectId,
      loopforgeRepositoryId: normalized.loopforgeRepositoryId,
      loopforgeWorkflowId: normalized.loopforgeWorkflowId,
      enabled: normalized.enabledFlag === 1,
    };
    setSubmitting(true);
    try {
      await superworkApi.saveProjectGitRepo(projectId, payload);
      message.success(editingId === undefined ? '仓库已绑定' : '仓库已更新');
      setFormOpen(false);
      setEditingId(undefined);
      form.resetFields();
      await load();
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '保存失败，请稍后重试',
      );
    } finally {
      setSubmitting(false);
    }
  };

  const unbind = async (repo: ProjectGitRepo) => {
    try {
      await superworkApi.deleteProjectGitRepo(projectId, repo.id);
      message.success('已解绑');
      await load();
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '解绑失败，请稍后重试',
      );
    }
  };

  const openCodeTaskModal = () => {
    codeTaskForm.setFieldsValue({
      repoId: enabledRepos[0]?.id,
      title: undefined,
      goal: undefined,
      requirePlanGate: true,
    });
    setCodeTaskOpen(true);
  };

  const submitCodeTask = async () => {
    const values = await codeTaskForm.validateFields();
    if (!values.repoId || !values.title?.trim() || !values.goal?.trim()) {
      return;
    }
    setCodeTaskSubmitting(true);
    try {
      const run = await superworkApi.createCodeTaskRun({
        projectId,
        repoId: values.repoId,
        title: values.title.trim(),
        goal: values.goal.trim(),
        skipPlanGate: values.requirePlanGate === false,
      });
      message.success('云端编码任务已发起');
      setCodeTaskOpen(false);
      codeTaskForm.resetFields();
      navigate(`/ai-runs?focus=${run.id}`);
    } catch (error) {
      message.error(
        error instanceof Error ? error.message : '发起编码任务失败，请稍后重试',
      );
    } finally {
      setCodeTaskSubmitting(false);
    }
  };

  return (
    <div>
      <Space style={{ marginBottom: 12 }}>
        {canManage && (
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>
            绑定仓库
          </Button>
        )}
        <Button
          icon={<CodeOutlined />}
          disabled={enabledRepos.length === 0}
          onClick={openCodeTaskModal}
        >
          发起 AI 编码
        </Button>
      </Space>
      {canManage && formOpen && (
        <Form
          form={form}
          layout="vertical"
          initialValues={EMPTY_FORM}
          style={{ maxWidth: 520, marginBottom: 12 }}
        >
          <Form.Item label="名称" name="name">
            <Input placeholder="选填，默认取仓库地址" allowClear />
          </Form.Item>
          <Form.Item label="仓库地址" name="repoUrl">
            <Input placeholder="https://git.example.com/group/repo.git" allowClear />
          </Form.Item>
          <Form.Item label="默认分支" name="defaultBranch">
            <Input placeholder="main" allowClear />
          </Form.Item>
          <Form.Item label="工作目录" name="workDir">
            <Input placeholder="sql/" allowClear />
          </Form.Item>
          <Form.Item label="Agent" name="agent">
            <Select options={AGENT_OPTIONS} />
          </Form.Item>
          <Form.Item label="凭据引用" name="credentialRef">
            <Input placeholder="选填，凭据标识而非明文" allowClear />
          </Form.Item>
          <Collapse
            ghost
            size="small"
            style={{ marginBottom: 12 }}
            items={[
              {
                key: 'loopforge',
                label: 'LoopForge 云端沙箱映射（可选）',
                children: (
                  <>
                    <Form.Item label="LoopForge 项目 ID" name="loopforgeProjectId">
                      <Input placeholder="如 proj_xxx（选填）" allowClear />
                    </Form.Item>
                    <Form.Item label="LoopForge 仓库 ID" name="loopforgeRepositoryId">
                      <Input placeholder="如 repo_xxx（选填）" allowClear />
                    </Form.Item>
                    <Form.Item label="LoopForge 工作流 ID" name="loopforgeWorkflowId">
                      <Input placeholder="如 wf_xxx（选填，留空用默认工作流）" allowClear />
                    </Form.Item>
                  </>
                ),
              },
            ]}
          />
          <Form.Item label="启用" name="enabled" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Space>
            <Button type="primary" loading={submitting} onClick={() => void submit()}>
              保存
            </Button>
            <Button
              onClick={() => {
                setFormOpen(false);
                setEditingId(undefined);
                form.resetFields();
              }}
            >
              取消
            </Button>
          </Space>
        </Form>
      )}
      <List
        loading={loading}
        locale={{ emptyText: '暂无绑定仓库' }}
        dataSource={repos}
        renderItem={(repo) => (
          <List.Item
            actions={
              canManage
                ? [
                    <Button key="edit" type="link" onClick={() => openEdit(repo)}>
                      编辑
                    </Button>,
                    <Popconfirm
                      key="unbind"
                      title="解绑该仓库吗？"
                      okText="解绑"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      onConfirm={() => void unbind(repo)}
                    >
                      <Button type="link" danger>
                        解绑
                      </Button>
                    </Popconfirm>,
                  ]
                : undefined
            }
          >
            <List.Item.Meta
              title={
                <>
                  {repoTitle(repo)}
                  {repo.enabled === 0 && (
                    <Tag style={{ marginLeft: 8 }}>已停用</Tag>
                  )}
                </>
              }
              description={repoDescription(repo)}
            />
          </List.Item>
        )}
      />

      <Modal
        title="发起 AI 云端编码"
        open={codeTaskOpen}
        onCancel={() => setCodeTaskOpen(false)}
        onOk={() => void submitCodeTask()}
        okText="发起任务"
        confirmLoading={codeTaskSubmitting}
        destroyOnHidden
      >
        <Form
          form={codeTaskForm}
          layout="vertical"
          initialValues={{ requirePlanGate: true }}
        >
          <Form.Item
            label="目标代码仓库"
            name="repoId"
            rules={[{ required: true, message: '请选择已启用的代码仓库' }]}
          >
            <Select
              placeholder="选择已启用的代码仓库"
              options={enabledRepos.map((r) => ({
                value: r.id,
                label: `${repoTitle(r)}（${r.defaultBranch || 'main'}）`,
              }))}
            />
          </Form.Item>
          <Form.Item
            label="任务标题"
            name="title"
            rules={[{ required: true, message: '请输入任务标题' }]}
          >
            <Input placeholder="例如：列表页新增导出按钮" maxLength={120} />
          </Form.Item>
          <Form.Item
            label="任务目标与约束"
            name="goal"
            rules={[{ required: true, message: '请输入任务目标' }]}
          >
            <Input.TextArea
              rows={4}
              placeholder="说明要改什么、验收标准及注意事项，系统会自动打包本项目近期事实与文件作为上下文"
              maxLength={2000}
            />
          </Form.Item>
          <Form.Item name="requirePlanGate" valuePropName="checked">
            <Checkbox>先出技术方案，经我拍板后再写代码（推荐）</Checkbox>
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}
