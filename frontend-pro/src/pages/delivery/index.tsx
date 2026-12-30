import { PlusOutlined } from '@ant-design/icons';
import { history, useParams, useSearchParams } from '@umijs/max';
import { Button, Input, Modal, message, Select, Space, Spin } from 'antd';
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  type DeliveryKpiSummary,
  type DeliveryListItem,
  type DeliveryProjectOption,
  deliveryApi,
} from '@/services/superwork/deliveryApi';
import DeliveryDetailView from './DeliveryDetailView';
import styles from './style.less';

type ViewMode = 'list' | 'board';

const STAGE_LABEL: Record<string, string> = {
  DRAFT: '草稿',
  CLARIFYING: '对话澄清',
  PLANNING: '方案设计',
  WAITING_APPROVAL: '待人工拍板',
  EXECUTING: '执行中',
  IN_ACCEPTANCE: '待终验收',
  CLOSED: '已归档',
  ABANDONED: '已废弃',
};

const TEMPLATE_LABEL: Record<string, string> = {
  CODE_BACKEND: '后端代码',
  CODE_FRONTEND: '前端代码',
  BUGFIX: '缺陷修复',
  DOC_PLAN: '非代码方案',
};

const BOARD_COLUMNS = [
  {
    key: 'early',
    title: '草稿与澄清',
    stages: ['DRAFT', 'CLARIFYING', 'PLANNING'],
  },
  {
    key: 'gate',
    title: '待人工拍板',
    stages: ['WAITING_APPROVAL'],
  },
  {
    key: 'exec',
    title: '执行与待验收',
    stages: ['EXECUTING', 'IN_ACCEPTANCE'],
  },
  {
    key: 'done',
    title: '已归档/废弃',
    stages: ['CLOSED', 'ABANDONED'],
  },
];

const EMPTY_KPI: DeliveryKpiSummary = {
  total: 0,
  active: 0,
  waitingApproval: 0,
  inAcceptance: 0,
  unknown: 0,
  closed: 0,
};

const DeliveryWorkbenchPage: React.FC = () => {
  const params = useParams<{ id?: string }>();
  const parsedId = params.id ? Number(params.id) : null;

  if (parsedId && Number.isFinite(parsedId) && parsedId > 0) {
    return <DeliveryDetailView itemId={parsedId} />;
  }

  return <DeliveryListOverview />;
};

const DeliveryListOverview: React.FC = () => {
  const [searchParams] = useSearchParams();
  const urlProjectId = searchParams.get('projectId')
    ? Number(searchParams.get('projectId'))
    : undefined;
  const urlOpenNew = searchParams.get('new') === '1';
  const urlDeriveFrom = searchParams.get('deriveFrom') || '';

  const [projects, setProjects] = useState<DeliveryProjectOption[]>([]);
  const [items, setItems] = useState<DeliveryListItem[]>([]);
  const [kpi, setKpi] = useState<DeliveryKpiSummary>(EMPTY_KPI);
  const [loading, setLoading] = useState(true);

  const [viewMode, setViewMode] = useState<ViewMode>('list');
  const [projectId, setProjectId] = useState<number | undefined>(
    urlProjectId && Number.isFinite(urlProjectId) ? urlProjectId : undefined,
  );
  const [stageFilter, setStageFilter] = useState<string>('ALL');
  const [keyword, setKeyword] = useState('');

  const [createOpen, setCreateOpen] = useState(urlOpenNew);
  const [creating, setCreating] = useState(false);
  const [newProjectId, setNewProjectId] = useState<number | undefined>(
    urlProjectId && Number.isFinite(urlProjectId) ? urlProjectId : undefined,
  );
  const [newTitle, setNewTitle] = useState(
    urlDeriveFrom ? `【承接 ${urlDeriveFrom}】` : '',
  );
  const [newDesc, setNewDesc] = useState('');
  const [newTemplate, setNewTemplate] = useState('CODE_BACKEND');

  const listSeqRef = useRef(0);
  const listAbortRef = useRef<AbortController | null>(null);
  const projAbortRef = useRef<AbortController | null>(null);
  const creatingRef = useRef(false);

  const writableProjects = useMemo(
    () => projects.filter((p) => p.canWrite),
    [projects],
  );

  useEffect(() => {
    const controller = new AbortController();
    projAbortRef.current = controller;
    deliveryApi
      .listProjects(controller.signal)
      .then((list) => {
        if (controller.signal.aborted) return;
        const safeList = list || [];
        setProjects(safeList);
        const firstWritable = safeList.find((p) => p.canWrite);
        setNewProjectId((prev) => {
          if (prev && safeList.some((p) => p.id === prev && p.canWrite)) {
            return prev;
          }
          return firstWritable?.id;
        });
      })
      .catch(() => {
        /* 列表接口会给出错误提示 */
      });
    return () => controller.abort();
  }, []);

  const loadList = useCallback(() => {
    listAbortRef.current?.abort();
    const controller = new AbortController();
    listAbortRef.current = controller;
    const seq = ++listSeqRef.current;

    setLoading(true);
    deliveryApi
      .list(
        {
          projectId,
          stage: stageFilter,
          q: keyword,
          page: 1,
          pageSize: 50,
        },
        controller.signal,
      )
      .then((res) => {
        if (controller.signal.aborted || seq !== listSeqRef.current) return;
        setItems(res.list || []);
        setKpi(res.kpi || EMPTY_KPI);
      })
      .catch((err) => {
        if (!controller.signal.aborted && seq === listSeqRef.current) {
          message.error(
            err instanceof Error ? err.message : '加载交付事项列表失败',
          );
        }
      })
      .finally(() => {
        if (!controller.signal.aborted && seq === listSeqRef.current) {
          setLoading(false);
        }
      });
  }, [projectId, stageFilter, keyword]);

  useEffect(() => {
    loadList();
    return () => {
      listAbortRef.current?.abort();
    };
  }, [loadList]);

  const handleCreate = async () => {
    if (creatingRef.current) return;
    if (!newProjectId) {
      message.warning('请选择所属项目空间');
      return;
    }
    if (!newTitle.trim()) {
      message.warning('请填写交付事项标题');
      return;
    }
    creatingRef.current = true;
    setCreating(true);
    try {
      const created = await deliveryApi.create({
        projectId: newProjectId,
        title: newTitle.trim(),
        description: newDesc.trim(),
        templateCode: newTemplate,
      });
      message.success(`已创建 ${created.itemNo}`);
      setCreateOpen(false);
      history.push(`/delivery/${created.id}`);
    } catch (err) {
      message.error(err instanceof Error ? err.message : '创建交付事项失败');
    } finally {
      creatingRef.current = false;
      setCreating(false);
    }
  };

  const kpiCards = useMemo(
    () => [
      { key: 'ALL', label: '全部交付事项', value: kpi.total, dot: styles.dotAccent },
      {
        key: 'WAITING_APPROVAL',
        label: '待人工拍板',
        value: kpi.waitingApproval,
        dot: styles.dotWarn,
      },
      {
        key: 'IN_ACCEPTANCE',
        label: '待终验收',
        value: kpi.inAcceptance,
        dot: styles.dotOk,
      },
      {
        key: 'UNKNOWN',
        label: '异常 UNKNOWN',
        value: kpi.unknown,
        dot: styles.dotDanger,
      },
    ],
    [kpi],
  );

  return (
    <div className={styles.deliveryPage}>
      <div className={styles.container}>
        <section className={styles.card}>
          <div className={styles.headerRow}>
            <div>
              <h1 className={styles.pageTitle}>需求交付工作台</h1>
              <div className={styles.subText}>
                围绕单个工作事项打通「想法 → 澄清 → 方案 → 拍板 → 执行 → 验收 → 回写」闭环，不绑死旧云效需求表。
              </div>
            </div>
            <Button
              type="primary"
              icon={<PlusOutlined />}
              disabled={!loading && writableProjects.length === 0}
              onClick={() => setCreateOpen(true)}
            >
              新建交付事项
            </Button>
          </div>
        </section>

        <div className={styles.kpiGrid}>
          {kpiCards.map((c) => (
            <button
              key={c.key}
              type="button"
              className={`${styles.kpiCard} ${
                stageFilter === c.key ? styles.kpiCardActive : ''
              }`}
              onClick={() => setStageFilter(c.key)}
            >
              <div className={styles.kpiLabel}>
                <span className={`${styles.dot} ${c.dot}`} />
                <span>{c.label}</span>
              </div>
              <div className={styles.kpiValue}>{c.value}</div>
            </button>
          ))}
        </div>

        <section className={styles.card}>
          <div className={styles.toolbar} style={{ marginBottom: 14 }}>
            <div className={styles.toolbarGroup}>
              <Select
                allowClear
                style={{ width: 200 }}
                placeholder="全部项目空间"
                value={projectId}
                options={projects.map((p) => ({ value: p.id, label: p.name }))}
                onChange={(val) => setProjectId(val)}
              />
              <Input.Search
                allowClear
                style={{ width: 240 }}
                placeholder="搜索编号、标题或说明"
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                onSearch={loadList}
              />
            </div>

            <div className={styles.segment} role="tablist" aria-label="视图切换">
              <button
                type="button"
                role="tab"
                aria-selected={viewMode === 'list'}
                className={`${styles.segmentBtn} ${
                  viewMode === 'list' ? styles.segmentBtnActive : ''
                }`}
                onClick={() => setViewMode('list')}
              >
                列表视图
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={viewMode === 'board'}
                className={`${styles.segmentBtn} ${
                  viewMode === 'board' ? styles.segmentBtnActive : ''
                }`}
                onClick={() => setViewMode('board')}
              >
                看板视图
              </button>
            </div>
          </div>

          <Spin spinning={loading}>
            {items.length === 0 && !loading ? (
              <div className={styles.emptyHint}>
                暂无符合条件的交付事项，可点击右上角「新建交付事项」快速起草。
              </div>
            ) : viewMode === 'list' ? (
              <div className={styles.listStack}>
                {items.map((it) => (
                  <button
                    key={it.id}
                    type="button"
                    className={styles.itemRow}
                    onClick={() => history.push(`/delivery/${it.id}`)}
                  >
                    <div className={styles.itemMain}>
                      <div className={styles.itemTitleRow}>
                        <span
                          className={`${styles.dot} ${
                            it.hasUnknown
                              ? styles.dotDanger
                              : it.stage === 'CLOSED'
                                ? styles.dotOk
                                : it.stage === 'WAITING_APPROVAL'
                                  ? styles.dotWarn
                                  : styles.dotAccent
                          }`}
                        />
                        <span className={styles.itemNo}>{it.itemNo}</span>
                        <span className={styles.itemTitle}>{it.title}</span>
                      </div>
                      <div className={styles.itemMeta}>
                        <span>{it.projectName}</span>
                        <span>{TEMPLATE_LABEL[it.templateCode] || it.templateCode}</span>
                        <span>{STAGE_LABEL[it.stage] || it.stage}</span>
                        <span>绑定事实 {it.boundFactCount}</span>
                        <span>第 {it.currentRound} 轮</span>
                        <span>发起人：{it.ownerName}</span>
                      </div>
                    </div>
                  </button>
                ))}
              </div>
            ) : (
              <div className={styles.boardGrid}>
                {BOARD_COLUMNS.map((col) => {
                  const colItems = items.filter((it) =>
                    col.stages.includes(it.stage),
                  );
                  return (
                    <div key={col.key} className={styles.boardCol}>
                      <div className={styles.boardColHeader}>
                        <span>{col.title}</span>
                        <span>{colItems.length}</span>
                      </div>
                      {colItems.map((it) => (
                        <button
                          key={it.id}
                          type="button"
                          className={styles.boardCard}
                          onClick={() => history.push(`/delivery/${it.id}`)}
                        >
                          <div className={styles.itemNo}>{it.itemNo}</div>
                          <div
                            style={{
                              fontWeight: 600,
                              fontSize: 14,
                              marginTop: 4,
                            }}
                          >
                            {it.title}
                          </div>
                          <div className={styles.itemMeta}>
                            <span>{it.projectName}</span>
                            <span>{STAGE_LABEL[it.stage] || it.stage}</span>
                          </div>
                        </button>
                      ))}
                    </div>
                  );
                })}
              </div>
            )}
          </Spin>
        </section>
      </div>

      <Modal
        open={createOpen}
        title="新建交付事项草稿"
        okText="创建并进入工作台"
        confirmLoading={creating}
        width="min(560px, 100vw)"
        onOk={handleCreate}
        onCancel={() => setCreateOpen(false)}
      >
        <div className={styles.dwPortal}>
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                所属项目空间
              </div>
              <Select
                style={{ width: '100%' }}
                value={newProjectId}
                placeholder="选择有写权限的项目空间"
                options={projects
                  .filter((p) => p.canWrite)
                  .map((p) => ({ value: p.id, label: p.name }))}
                onChange={setNewProjectId}
              />
            </div>

            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                交付模板
              </div>
              <Select
                style={{ width: '100%' }}
                value={newTemplate}
                onChange={setNewTemplate}
                options={[
                  { value: 'CODE_BACKEND', label: '后端代码交付' },
                  { value: 'CODE_FRONTEND', label: '前端代码交付' },
                  { value: 'BUGFIX', label: '缺陷修复交付' },
                  { value: 'DOC_PLAN', label: '非代码方案/文档交付' },
                ]}
              />
            </div>

            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                事项标题
              </div>
              <Input
                value={newTitle}
                maxLength={200}
                placeholder="简明描述要交付的工作事项"
                onChange={(e) => setNewTitle(e.target.value)}
              />
            </div>

            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                背景说明（可选，不强绑代码仓、不强求已有事实）
              </div>
              <Input.TextArea
                rows={3}
                value={newDesc}
                placeholder="补充上下文与预期结果，创建后可在详情页继续澄清并勾选共享事实"
                onChange={(e) => setNewDesc(e.target.value)}
              />
            </div>
          </Space>
        </div>
      </Modal>
    </div>
  );
};

export default DeliveryWorkbenchPage;
