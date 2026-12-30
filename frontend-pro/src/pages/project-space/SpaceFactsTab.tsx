import { PlusOutlined, SearchOutlined, UploadOutlined } from '@ant-design/icons';
import {
  Button,
  Drawer,
  Form,
  Input,
  Modal,
  message,
  Pagination,
  Select,
  Space,
  Spin,
  Tabs,
} from 'antd';
import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  type FactVisibility,
  type ProjectSpaceFact,
  projectSpaceApi,
} from '@/services/superwork/projectSpaceApi';
import styles from './style.less';

interface SpaceFactsTabProps {
  projectId: number;
  canWrite: boolean;
  isProjectManager: boolean;
  currentUserId?: number | null;
  externalSelectedFact?: ProjectSpaceFact | null;
  onClearExternalFact?: () => void;
  composeSignal?: number;
  onConsumeCompose?: () => void;
  onMutated?: () => void;
}

const SOURCE_CHIPS: { value: string; label: string }[] = [
  { value: '', label: '全部' },
  { value: 'EMAIL', label: '邮件同步' },
  { value: 'KEY_MATTER', label: '大事儿' },
  { value: 'WORKITEM', label: '工作项' },
  { value: 'MEETING', label: '会议' },
  { value: 'FILE_UPLOAD', label: '项目文件' },
  { value: 'NOTE', label: '笔记' },
  { value: 'CHAT_EXPORT', label: '聊天' },
  { value: 'ARTIFACT', label: '制品回写' },
];

const SOURCE_MAP = Object.fromEntries(
  SOURCE_CHIPS.filter((c) => c.value).map((c) => [c.value, c.label]),
);

const VISIBILITY_OPTIONS: { value: FactVisibility; label: string }[] = [
  { value: 'PROJECT', label: '项目共享（AI 可见）' },
  { value: 'PRIVATE_COMPANY', label: '公司内部（AI 拦截）' },
  { value: 'OWNER', label: '仅自己可见（AI 拦截）' },
];

const VISIBILITY_LABEL: Record<string, string> = {
  PROJECT: '项目共享',
  PRIVATE_COMPANY: '公司内部',
  OWNER: '仅自己可见',
};

const SpaceFactsTab: React.FC<SpaceFactsTabProps> = ({
  projectId,
  canWrite,
  isProjectManager,
  currentUserId,
  externalSelectedFact,
  onClearExternalFact,
  composeSignal,
  onConsumeCompose,
  onMutated,
}) => {
  const [sourceType, setSourceType] = useState<string>('');
  const [visibilityFilter, setVisibilityFilter] = useState<string>('');
  const [keyword, setKeyword] = useState<string>('');
  const [debouncedKeyword, setDebouncedKeyword] = useState<string>('');
  const [page, setPage] = useState<number>(1);
  const [pageSize, setPageSize] = useState<number>(20);
  const [loading, setLoading] = useState<boolean>(false);
  const [facts, setFacts] = useState<ProjectSpaceFact[]>([]);
  const [total, setTotal] = useState<number>(0);

  const [activeFact, setActiveFact] = useState<ProjectSpaceFact | null>(null);
  const [savingVisibility, setSavingVisibility] = useState<boolean>(false);

  const [composeOpen, setComposeOpen] = useState<boolean>(false);
  const [composeTab, setComposeTab] = useState<'note' | 'file'>('note');
  const [submitting, setSubmitting] = useState<boolean>(false);
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [fileNote, setFileNote] = useState<string>('');
  const [fileVisibility, setFileVisibility] =
    useState<FactVisibility>('PROJECT');
  const [noteForm] = Form.useForm();

  const requestSeqRef = useRef<number>(0);
  const fetchAbortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedKeyword(keyword.trim());
      setPage(1);
    }, 260);
    return () => window.clearTimeout(timer);
  }, [keyword]);

  useEffect(() => {
    setPage(1);
    setActiveFact(null);
    setFacts([]);
    setTotal(0);
  }, [projectId]);

  useEffect(() => {
    if (externalSelectedFact) {
      setActiveFact(externalSelectedFact);
    }
  }, [externalSelectedFact]);

  useEffect(() => {
    if (composeSignal && composeSignal > 0 && canWrite) {
      setComposeOpen(true);
      onConsumeCompose?.();
    }
  }, [composeSignal, canWrite, onConsumeCompose]);

  const fetchFacts = useCallback(() => {
    fetchAbortRef.current?.abort();
    const controller = new AbortController();
    fetchAbortRef.current = controller;
    const { signal } = controller;

    const seq = ++requestSeqRef.current;
    setLoading(true);
    projectSpaceApi
      .listFacts(
        projectId,
        {
          types: sourceType || undefined,
          q: debouncedKeyword || undefined,
          visibility: visibilityFilter || undefined,
          page,
          pageSize,
        },
        signal,
      )
      .then((res) => {
        if (signal.aborted || seq !== requestSeqRef.current) return;
        setFacts(res.list || []);
        setTotal(res.total || 0);
      })
      .catch((err) => {
        if (signal.aborted || seq !== requestSeqRef.current) return;
        message.error(err instanceof Error ? err.message : '加载项目事实失败');
      })
      .finally(() => {
        if (!signal.aborted && seq === requestSeqRef.current) {
          setLoading(false);
        }
      });
    return () => controller.abort();
  }, [
    projectId,
    sourceType,
    debouncedKeyword,
    visibilityFilter,
    page,
    pageSize,
  ]);

  useEffect(() => fetchFacts(), [fetchFacts]);

  const handleVisibilityChange = async (nextVis: FactVisibility) => {
    if (!activeFact) return;
    setSavingVisibility(true);
    try {
      const updated = await projectSpaceApi.updateFactVisibility(
        projectId,
        activeFact.id,
        nextVis,
      );
      setActiveFact(updated);
      setFacts((prev) =>
        prev.map((item) => (item.id === updated.id ? updated : item)),
      );
      message.success('可见性已更新');
      onMutated?.();
    } catch (err) {
      message.error(err instanceof Error ? err.message : '修改可见性失败');
    } finally {
      setSavingVisibility(false);
    }
  };

  const handleSubmitNote = async () => {
    try {
      const values = await noteForm.validateFields();
      setSubmitting(true);
      await projectSpaceApi.addNoteFact(projectId, {
        title: values.title,
        body: values.body,
        visibility: values.visibility || 'PROJECT',
      });
      message.success('已补充项目笔记');
      noteForm.resetFields();
      setComposeOpen(false);
      setPage(1);
      fetchFacts();
      onMutated?.();
    } catch (err) {
      if (err instanceof Error && err.message) {
        message.error(err.message);
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleSubmitFile = async () => {
    if (!selectedFile) {
      message.warning('请先选择要上传的文件');
      return;
    }
    setSubmitting(true);
    try {
      await projectSpaceApi.uploadFactFile(
        projectId,
        selectedFile,
        fileNote,
        fileVisibility,
      );
      message.success('文件已上传并写入项目事实');
      setSelectedFile(null);
      setFileNote('');
      setFileVisibility('PROJECT');
      setComposeOpen(false);
      setPage(1);
      fetchFacts();
      onMutated?.();
    } catch (err) {
      message.error(err instanceof Error ? err.message : '上传文件失败');
    } finally {
      setSubmitting(false);
    }
  };

  const activeVis =
    (activeFact?.effectiveVisibility || activeFact?.visibility || 'PROJECT') as FactVisibility;
  const isActiveFactActor =
    activeFact !== null &&
    currentUserId !== null &&
    currentUserId !== undefined &&
    activeFact.actorId === currentUserId;
  const canEditActiveFactVisibility =
    Boolean(activeFact) &&
    canWrite &&
    (activeVis === 'OWNER'
      ? isActiveFactActor
      : isActiveFactActor || isProjectManager);
  const drawerVisibilityOptions = VISIBILITY_OPTIONS.map((opt) => ({
    ...opt,
    disabled:
      (opt.value === 'OWNER' && !isActiveFactActor) ||
      (opt.value === 'PROJECT' &&
        activeVis === 'PRIVATE_COMPANY' &&
        !isProjectManager),
  }));

  return (
    <div className={styles.card}>
      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          justifyContent: 'space-between',
          alignItems: 'center',
          gap: 12,
          marginBottom: 14,
        }}
      >
        <div className={styles.chipBar} role="group" aria-label="来源筛选">
          {SOURCE_CHIPS.map((chip) => (
            <button
              key={chip.value || 'ALL'}
              type="button"
              className={`${styles.chip} ${sourceType === chip.value ? styles.chipActive : ''}`}
              onClick={() => {
                setSourceType(chip.value);
                setPage(1);
              }}
            >
              {chip.label}
            </button>
          ))}
        </div>

        <Space wrap>
          <Input
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索标题或正文关键词"
            aria-label="搜索项目事实"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            style={{ width: 220 }}
          />
          <Select
            allowClear
            placeholder="可见性"
            aria-label="可见性筛选"
            value={visibilityFilter || undefined}
            onChange={(val) => {
              setVisibilityFilter(val || '');
              setPage(1);
            }}
            style={{ width: 136 }}
            options={[
              { value: 'PROJECT', label: '项目共享' },
              { value: 'PRIVATE_COMPANY', label: '公司内部' },
              { value: 'OWNER', label: '仅自己可见' },
            ]}
          />
          {canWrite && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => setComposeOpen(true)}
            >
              补充事实 / 文件
            </Button>
          )}
        </Space>
      </div>

      <Spin spinning={loading}>
        {facts.length === 0 ? (
          <div className={styles.emptyHint}>
            {debouncedKeyword || sourceType || visibilityFilter
              ? '当前筛选条件下没有匹配的事实'
              : '该项目暂无可见事实'}
          </div>
        ) : (
          <div>
            {facts.map((fact) => {
              const vis =
                fact.effectiveVisibility || fact.visibility || 'PROJECT';
              return (
                <div
                  key={fact.id}
                  className={styles.listRow}
                  role="button"
                  tabIndex={0}
                  onClick={() => setActiveFact(fact)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      setActiveFact(fact);
                    }
                  }}
                >
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div className={styles.rowTitle}>
                      {fact.title || `事实 #${fact.id}`}
                    </div>
                    {(fact.digest || fact.body) && (
                      <div className={styles.rowDigest}>
                        {fact.digest || fact.body}
                      </div>
                    )}
                    <div className={styles.rowMeta}>
                      <span>{SOURCE_MAP[fact.sourceType] || fact.sourceType}</span>
                      <span>{VISIBILITY_LABEL[vis] || vis}</span>
                      {fact.sourceRef && <span>来源：{fact.sourceRef}</span>}
                      <span>
                        {(fact.happenedAt || fact.createdAt || '').slice(0, 16)}
                      </span>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </Spin>

      {total > pageSize && (
        <div
          style={{
            display: 'flex',
            justifyContent: 'flex-end',
            marginTop: 16,
          }}
        >
          <Pagination
            current={page}
            pageSize={pageSize}
            total={total}
            showSizeChanger
            onChange={(p, ps) => {
              setPage(p);
              setPageSize(ps);
            }}
          />
        </div>
      )}

      <Drawer
        open={Boolean(activeFact)}
        onClose={() => {
          setActiveFact(null);
          onClearExternalFact?.();
        }}
        title={activeFact?.title || '事实详情'}
        width="min(520px, 100vw)"
        rootClassName={styles.psPortal}
      >
        {activeFact && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div className={styles.rowMeta} style={{ marginTop: 0 }}>
              <span>[fact:{activeFact.id}]</span>
              <span>
                {SOURCE_MAP[activeFact.sourceType] || activeFact.sourceType}
              </span>
              {activeFact.sourceRef && <span>锚点：{activeFact.sourceRef}</span>}
            </div>

            {canEditActiveFactVisibility ? (
              <div>
                <div className={styles.kpiLabel} style={{ marginBottom: 6 }}>
                  可见性控制
                </div>
                <Select
                  aria-label="修改事实可见性"
                  value={activeVis}
                  loading={savingVisibility}
                  style={{ width: '100%' }}
                  options={drawerVisibilityOptions}
                  onChange={(val) =>
                    handleVisibilityChange(val as FactVisibility)
                  }
                />
              </div>
            ) : (
              <div>
                <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                  可见范围
                </div>
                <div className={styles.rowTitle}>
                  {VISIBILITY_LABEL[activeVis] || activeVis}
                </div>
              </div>
            )}

            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 6 }}>
                正文内容
              </div>
              <div className={styles.factBodyBox}>
                {activeFact.body || activeFact.digest || '无正文内容'}
              </div>
            </div>
          </div>
        )}
      </Drawer>

      <Modal
        open={composeOpen}
        onCancel={() => setComposeOpen(false)}
        title="补充项目事实或上传文件"
        okText={composeTab === 'note' ? '保存笔记' : '上传文件'}
        confirmLoading={submitting}
        onOk={composeTab === 'note' ? handleSubmitNote : handleSubmitFile}
        destroyOnClose
      >
        <Tabs
          activeKey={composeTab}
          onChange={(k) => setComposeTab(k as 'note' | 'file')}
          items={[
            {
              key: 'note',
              label: '补充笔记',
              children: (
                <Form
                  form={noteForm}
                  layout="vertical"
                  initialValues={{ visibility: 'PROJECT' }}
                >
                  <Form.Item
                    name="title"
                    label="标题"
                    rules={[{ required: true, message: '请输入标题' }]}
                  >
                    <Input placeholder="例如：评审决议 / 架构约束" />
                  </Form.Item>
                  <Form.Item
                    name="body"
                    label="内容"
                    rules={[{ required: true, message: '请输入详细说明' }]}
                  >
                    <Input.TextArea
                      rows={4}
                      placeholder="记录团队结论、背景依据或约束"
                    />
                  </Form.Item>
                  <Form.Item name="visibility" label="可见范围">
                    <Select options={VISIBILITY_OPTIONS} />
                  </Form.Item>
                </Form>
              ),
            },
            {
              key: 'file',
              label: '上传项目文件',
              children: (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                  <div>
                    <label
                      htmlFor="space-fact-file-input"
                      style={{ display: 'inline-block', marginBottom: 6 }}
                    >
                      选择文件
                    </label>
                    <div>
                      <input
                        id="space-fact-file-input"
                        type="file"
                        onChange={(e) =>
                          setSelectedFile(e.target.files?.[0] || null)
                        }
                      />
                    </div>
                  </div>
                  <Input
                    prefix={<UploadOutlined />}
                    placeholder="补充说明（可选）"
                    value={fileNote}
                    onChange={(e) => setFileNote(e.target.value)}
                  />
                  <Select
                    value={fileVisibility}
                    onChange={(v) => setFileVisibility(v as FactVisibility)}
                    options={VISIBILITY_OPTIONS}
                  />
                </div>
              ),
            },
          ]}
        />
      </Modal>
    </div>
  );
};

export default SpaceFactsTab;
