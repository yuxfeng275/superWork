import { ReloadOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { history } from '@umijs/max';
import { skipToken, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Drawer,
  Input,
  List,
  message,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
} from 'antd';
import type { TableProps } from 'antd';
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import {
  type AiArtifact,
  type AiGateRow,
  type AiRunNodeRow,
  ApiRequestError,
  type AiRunRow,
  superworkApi,
} from '@/services/superwork/api';
import styles from './index.module.css';

const RUN_STATUS: Record<string, { color: string; label: string }> = {
  PENDING: { color: 'default', label: '待开始' },
  RUNNING: { color: 'processing', label: '进行中' },
  WAITING_HUMAN: { color: 'gold', label: '等人审批' },
  SUCCEEDED: { color: 'green', label: '完成' },
  PARTIAL: { color: 'orange', label: '部分完成' },
  FAILED: { color: 'red', label: '失败' },
  CANCELLED: { color: 'default', label: '已取消' },
};

const NODE_STATUS: Record<string, { color: string; label: string }> = {
  PENDING: { color: 'default', label: '待开始' },
  READY: { color: 'blue', label: '就绪' },
  RUNNING: { color: 'processing', label: '执行中' },
  WAITING_GATE: { color: 'gold', label: '待审批' },
  SUCCEEDED: { color: 'green', label: '成功' },
  FAILED: { color: 'red', label: '失败' },
  UNKNOWN: { color: 'volcano', label: '结果未知' },
  CANCELLED: { color: 'default', label: '已取消' },
};

const RUN_KIND: Record<string, string> = {
  NIGHT_BATCH: '夜间接续',
  SYNC_CHECK: '资料检查',
  M2_QUEUE: '研发任务',
  CODE_TASK: '云端编码',
  ADHOC: '临时运行',
};

const FLOW_NAME: Record<string, string> = {
  'night-brief': '夜间接续',
  'fact-sync': '资料检查',
  'code-delivery': '云端编码',
};

const TRIGGER_SOURCE: Record<string, string> = {
  AUTOLOOP: '自动触发',
  CRON: '定时触发',
  API: '手动触发',
  EVENT: '事件触发',
};

const NODE_NAME: Record<string, string> = {
  facts: '读取项目资料',
  draft: '整理待评审方案',
  brief: '生成晨报',
  context_pack: '上下文打包',
  plan: '技术方案',
  plan_gate: '方案拍板',
  code_exec: '沙箱编码提 PR',
};

const GATE_STATUS: Record<string, { color: string; label: string }> = {
  PENDING: { color: 'gold', label: '待拍板' },
  APPROVED: { color: 'green', label: '已通过' },
  REJECTED: { color: 'red', label: '已打回' },
  APPROVED_RETRY: { color: 'blue', label: '已批准重试' },
  EXPIRED: { color: 'default', label: '已过期' },
};

const ARTIFACT_KIND: Record<string, string> = {
  PLAN: '技术方案',
  PATCH: '代码补丁',
  FIX_NOTE: '修复说明',
  REVIEW_FIX: '审查修复',
  CHECKLIST: '检查清单',
  DECISION: '审批记录',
};

const NODE_REASON: Record<string, string> = {
  NO_FACTS: '近期没有可用的项目资料',
  BRIEF_LOCKED: '晨报已经送达，保留已送达版本',
  UNKNOWN_OUTCOME: '可能已产生结果，需先核对',
};

const time = (value?: string | null) =>
  value ? value.replace('T', ' ').slice(0, 19) : '—';

/** 仅允许 http/https 外链，防范存储型 javascript: XSS。 */
const isSafeHttpUrl = (url?: string | null): url is string =>
  Boolean(url && /^https?:\/\//i.test(url.trim()));

const parseFocusRunId = (search: string): number | null => {
  const raw = new URLSearchParams(search).get('focus');
  const id = raw ? Number(raw) : NaN;
  return Number.isFinite(id) && id > 0 ? id : null;
};

const queryOptions = { retry: false, refetchOnWindowFocus: false, refetchOnReconnect: false } as const;

const listKey = ['ai-runs'] as const;
const detailKey = ['ai-run-detail'] as const;
const unavailableCodes = new Set([401, 403, 404]);

type RunRead<T> = { value: T } | { unavailable: true };

/** 权限拒绝或记录消失时，用状态替换缓存中的旧业务数据；临时失败照常走查询错误。 */
async function readRunData<T>(read: () => Promise<T>): Promise<RunRead<T>> {
  try {
    return { value: await read() };
  } catch (error) {
    if (error instanceof ApiRequestError && (
      unavailableCodes.has(error.status) ||
      (error.code !== undefined && unavailableCodes.has(error.code))
    )) {
      return { unavailable: true };
    }
    throw error;
  }
}

export default function AiRunsPage() {
  const queryClient = useQueryClient();
  const [status, setStatus] = useState<string>();
  const [selected, setSelected] = useState<Pick<AiRunRow, 'id' | 'runNo'> | null>(() => {
    if (typeof window === 'undefined') return null;
    const focusId = parseFocusRunId(window.location.search);
    return focusId ? { id: focusId, runNo: '' } : null;
  });
  const [gateReasons, setGateReasons] = useState<Record<number, string>>({});
  const [decidingGateId, setDecidingGateId] = useState<number | null>(null);

  useEffect(() => {
    if (typeof window === 'undefined') return undefined;
    const syncFocusFromSearch = (search: string) => {
      const focusId = parseFocusRunId(search);
      if (focusId) {
        setSelected((prev) => (prev?.id === focusId ? prev : { id: focusId, runNo: '' }));
      }
    };
    const onPopState = () => syncFocusFromSearch(window.location.search);
    window.addEventListener('popstate', onPopState);
    let unlisten: (() => void) | undefined;
    try {
      if (typeof history?.listen === 'function') {
        unlisten = history.listen((update: { location?: { search?: string } }) => {
          syncFocusFromSearch(update?.location?.search ?? window.location.search);
        });
      }
    } catch {
      /* 单测无 Router 环境安全降级 */
    }
    return () => {
      window.removeEventListener('popstate', onPopState);
      unlisten?.();
    };
  }, []);
  const drawerOpen = useRef(false);
  const drawerEntered = useRef(false);
  const pendingClose = useRef<{ beforeEntry: boolean } | null>(null);
  const detailTrigger = useRef<HTMLElement | null>(null);
  const refreshButton = useRef<HTMLButtonElement | HTMLAnchorElement | null>(null);
  const restoreDetailFocus = useCallback((close: { beforeEntry: boolean }) => {
    if (drawerOpen.current || pendingClose.current !== close) return;
    const trigger = detailTrigger.current;
    const target = trigger?.isConnected ? trigger : refreshButton.current;
    pendingClose.current = null;
    detailTrigger.current = null;
    target?.focus({ preventScroll: true });
  }, []);

  useLayoutEffect(() => {
    const close = pendingClose.current;
    if (selected || !close?.beforeEntry) return;
    // 尚未入场的抽屉可能直接卸载，组件库不一定发出退场回调。
    const frame = window.requestAnimationFrame(() => restoreDetailFocus(close));
    return () => window.cancelAnimationFrame(frame);
  }, [selected, restoreDetailFocus]);

  const list = useQuery({
    ...queryOptions,
    queryKey: [...listKey, status],
    queryFn: ({ signal }) => readRunData(() => superworkApi.listAiRuns({ status }, signal)),
  });
  const listUnavailable = list.data != null && 'unavailable' in list.data;
  const runs = list.data && 'value' in list.data ? list.data.value : undefined;
  const detailQuery = useQuery({
    ...queryOptions,
    queryKey: [...detailKey, selected?.id],
    queryFn: selected && !listUnavailable
      ? async ({ signal }) => {
          const id = selected.id;
          const result = await readRunData(() => superworkApi.getAiRun(id, signal));
          if ('unavailable' in result && !signal.aborted) {
            // 先取消所有旧列表读取，避免出发较早的响应把已拒绝的行写回来。
            void queryClient.cancelQueries({ queryKey: listKey });
            queryClient.setQueriesData<RunRead<AiRunRow[]>>({ queryKey: listKey }, (cached) =>
              cached && 'value' in cached && cached.value.some((row) => row.id === id)
                ? { value: cached.value.filter((row) => row.id !== id) }
                : cached,
            );
            // 原筛选尚无可用结果时才重新取一次，已有列表继续保留其余记录。
            void queryClient.refetchQueries({ queryKey: listKey, type: 'active',
              predicate: (query) => query.state.data === undefined });
          }
          return result;
        }
      : skipToken,
  });
  const detailUnavailable = listUnavailable ||
    (detailQuery.data != null && 'unavailable' in detailQuery.data);
  const detailChecking = detailQuery.isPending || detailQuery.fetchStatus !== 'idle';
  const detail = !detailUnavailable && !detailChecking &&
    detailQuery.data && 'value' in detailQuery.data ? detailQuery.data.value : undefined;

  useEffect(() => {
    if (listUnavailable) {
      queryClient.removeQueries({ queryKey: listKey, type: 'inactive' });
      queryClient.removeQueries({ queryKey: detailKey });
    }
  }, [listUnavailable, queryClient]);

  const handleDecideGate = async (runId: number, gate: AiGateRow, approve: boolean) => {
    const reason = (gateReasons[gate.id] ?? '').trim();
    if (!approve && !reason) {
      message.warning('打回必须填写原因');
      return;
    }
    setDecidingGateId(gate.id);
    try {
      await superworkApi.decideRunGate(runId, gate.id, {
        approve,
        reason: reason || undefined,
        expectedAttempt: gate.requestedAttempt ?? 0,
        expectedRework: gate.requestedRework ?? 0,
      });
      message.success(
        approve
          ? '已审批通过，正在自动推进后续步骤'
          : '已打回该方案，本次编码运行已终止',
      );
      setGateReasons((prev) => {
        const next = { ...prev };
        delete next[gate.id];
        return next;
      });
      await Promise.all([detailQuery.refetch(), list.refetch()]);
    } catch (error) {
      if (error instanceof ApiRequestError && (error.status === 409 || error.code === 409)) {
        message.warning(error.message || '该审批状态已变化，已为您刷新最新详情');
        await Promise.all([detailQuery.refetch(), list.refetch()]);
      } else {
        message.error(error instanceof Error ? error.message : '操作失败，请稍后重试');
      }
    } finally {
      setDecidingGateId(null);
    }
  };

  const columns: TableProps<AiRunRow>['columns'] = [
    {
      title: '批次',
      dataIndex: 'runNo',
      width: 190,
      render: (value: string | null, row) => (
        <Button type="link" className={styles.runLink}
          onClick={(event) => {
            if (!drawerOpen.current) drawerEntered.current = false;
            drawerOpen.current = true;
            pendingClose.current = null;
            detailTrigger.current = event.currentTarget;
            setSelected({ id: row.id, runNo: row.runNo });
          }}>
          {value || `#${row.id}`}
        </Button>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 110,
      render: (value: string) => {
        const meta = RUN_STATUS[value] || { color: 'default', label: value };
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '类型', dataIndex: 'kind', width: 130,
      render: (value: string) => RUN_KIND[value] ?? '其他运行',
    },
    {
      title: '流程', dataIndex: 'sopCode', width: 140,
      render: (value: string) => FLOW_NAME[value] ?? '自定义流程',
    },
    { title: '项目', dataIndex: 'projectId', width: 90, render: (value: number | null) => value ?? '—' },
    { title: '业务日', dataIndex: 'bizDate', width: 110 },
    {
      title: '触发', dataIndex: 'triggerSource', width: 100,
      render: (value: string) => TRIGGER_SOURCE[value] ?? '其他方式',
    },
    {
      title: '开始',
      dataIndex: 'startedAt',
      width: 170,
      render: (value?: string | null) => time(value),
    },
    {
      title: '结束',
      dataIndex: 'finishedAt',
      width: 170,
      render: (value?: string | null) => time(value),
    },
    {
      title: '结论',
      dataIndex: 'summary',
      ellipsis: true,
      render: (value?: string | null) => value || '—',
    },
  ];

  const nodeColumns: TableProps<AiRunNodeRow>['columns'] = [
    {
      title: '步骤', dataIndex: 'nodeKey', width: 150,
      render: (value: string, row) => NODE_NAME[value] ?? `步骤 ${row.seq}`,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (value: string) => {
        const meta = NODE_STATUS[value] || { color: 'default', label: value };
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '尝试',
      dataIndex: 'attempt',
      width: 90,
      render: (value: number, row) => `${value}/${row.maxAttempt}`,
    },
    { title: '返工', dataIndex: 'reworkCount', width: 70 },
    {
      title: '处理说明',
      dataIndex: 'errorCode',
      render: (value: string | null | undefined, row) =>
        NODE_REASON[value ?? ''] ?? (row.status === 'UNKNOWN'
          ? NODE_REASON.UNKNOWN_OUTCOME
          : row.status === 'FAILED' ? '处理失败，可联系管理员查看原因' : '—'),
    },
    {
      title: '结束',
      dataIndex: 'finishedAt',
      width: 170,
      render: (value?: string | null) => time(value),
    },
  ];

  return (
    <>
      <Card
        title={
          <Space>
            <ThunderboltOutlined />
            AI 运行记录
          </Space>
        }
      >
        <div className={styles.toolbar}>
          <Select
            aria-label="按状态筛选"
            allowClear
            placeholder="按状态筛选"
            style={{ width: 160 }}
            value={status}
            onChange={setStatus}
            options={Object.entries(RUN_STATUS).map(([value, meta]) => ({
              value,
              label: meta.label,
            }))}
          />
          <Button ref={refreshButton} aria-label="刷新" icon={<ReloadOutlined />}
            onClick={() => void list.refetch()} loading={list.isFetching}>
            刷新
          </Button>
        </div>
        {listUnavailable || list.isError ? (
          <Alert className={styles.feedback} type="error" showIcon
            title={listUnavailable
              ? '运行记录已不可查看'
              : runs ? '刷新失败，仍显示上次加载的记录' : '运行记录加载失败，请刷新重试'} />
        ) : null}
        <div aria-label="运行记录" role="region">
          <Table
            rowKey="id"
            size="small"
            loading={list.isPending}
            columns={columns}
            dataSource={runs}
            scroll={{ x: 1350 }}
            pagination={{ pageSize: 10, hideOnSinglePage: true }}
            locale={{ emptyText: list.isError || listUnavailable ? '暂无可查看的记录' : '还没有运行记录' }}
          />
        </div>
      </Card>

      <Drawer
        size="min(860px, 100vw)"
        open={selected !== null}
        onClose={() => {
          drawerOpen.current = false;
          pendingClose.current = { beforeEntry: !drawerEntered.current };
          setSelected(null);
        }}
        focusable={{ focusTriggerAfterClose: false }}
        afterOpenChange={(open) => {
          if (open) {
            if (drawerOpen.current) drawerEntered.current = true;
            return;
          }
          if (pendingClose.current) restoreDetailFocus(pendingClose.current);
        }}
        title={selected ? `运行详情 ${selected.runNo || `#${selected.id}`}` : '运行详情'}
        destroyOnHidden
      >
        {selected && !detailUnavailable && detailChecking ? (
          <div className={styles.detailLoading} role="status">
            <Spin size="small" />
            <span>{detailQuery.fetchStatus === 'paused' ? '等待联网核验运行详情' : '正在加载运行详情'}</span>
          </div>
        ) : null}
        {detailUnavailable ? (
          <Alert className={styles.feedback} type="warning" showIcon title="这条运行记录已不可查看" />
        ) : null}
        {!detailUnavailable && detailQuery.isError && !detailChecking ? (
          <Alert
            className={styles.feedback}
            type="error"
            showIcon
            title={detail ? '刷新详情失败，仍显示上次加载的内容' : '运行详情加载失败'}
            action={
              <Button aria-label="重试" size="small" onClick={() => void detailQuery.refetch()}>
                重试
              </Button>
            }
          />
        ) : null}
        {detail ? (
          <div className={styles.detail}>
            <Descriptions column={{ xs: 1, sm: 1, md: 2 }} size="small" bordered>
              <Descriptions.Item label="状态">
                {RUN_STATUS[detail.run.status]?.label || detail.run.status}
              </Descriptions.Item>
              <Descriptions.Item label="流程">
                {FLOW_NAME[detail.run.sopCode] ?? '自定义流程'}
              </Descriptions.Item>
              <Descriptions.Item label="业务日">{detail.run.bizDate}</Descriptions.Item>
              <Descriptions.Item label="触发">
                {TRIGGER_SOURCE[detail.run.triggerSource] ?? '其他方式'}
              </Descriptions.Item>
              <Descriptions.Item label="开始">{time(detail.run.startedAt)}</Descriptions.Item>
              <Descriptions.Item label="结束">{time(detail.run.finishedAt)}</Descriptions.Item>
              <Descriptions.Item label="结论" span="filled">
                {detail.run.summary || '—'}
              </Descriptions.Item>
              <Descriptions.Item label="结果未知的调用" span="filled">
                {detail.unknownInvocations ? (
                  <Tag color="volcano" className={styles.wrappingTag}>
                    {detail.unknownInvocations} 次 · 可能已写入，请先核对再重跑
                  </Tag>
                ) : (
                  '0'
                )}
              </Descriptions.Item>
            </Descriptions>
            <div aria-label="运行步骤" role="region">
              <Table
                rowKey="id"
                size="small"
                columns={nodeColumns}
                dataSource={detail.nodes}
                scroll={{ x: 780 }}
                pagination={false}
                locale={{ emptyText: '还没有运行步骤' }}
              />
            </div>

            {detail.gates && detail.gates.length > 0 ? (
              <div aria-label="审批闸门" role="region" style={{ marginTop: 16 }}>
                <Typography.Title level={5} style={{ marginBottom: 8 }}>
                  审批闸门
                </Typography.Title>
                <Space direction="vertical" style={{ width: '100%' }} size={12}>
                  {detail.gates.map((gate) => {
                    const meta = GATE_STATUS[gate.status] || {
                      color: 'default',
                      label: gate.status,
                    };
                    const isPending = gate.status === 'PENDING';
                    return (
                      <Card
                        key={gate.id}
                        size="small"
                        title={`闸门 #${gate.id}`}
                        extra={<Tag color={meta.color}>{meta.label}</Tag>}
                      >
                        <Typography.Paragraph style={{ marginBottom: isPending ? 10 : 0 }}>
                          {gate.question || '等待人工拍板放行'}
                        </Typography.Paragraph>
                        {gate.decision ? (
                          <Typography.Text type="secondary">
                            审批意见：{gate.decision}
                          </Typography.Text>
                        ) : null}
                        {isPending ? (
                          <Space direction="vertical" style={{ width: '100%' }} size={8}>
                            <Input
                              placeholder="审批说明（打回时必填）"
                              value={gateReasons[gate.id] ?? ''}
                              onChange={(e) =>
                                setGateReasons((prev) => ({
                                  ...prev,
                                  [gate.id]: e.target.value,
                                }))
                              }
                            />
                            <Space>
                              <Button
                                type="primary"
                                size="small"
                                loading={decidingGateId === gate.id}
                                onClick={() => void handleDecideGate(detail.run.id, gate, true)}
                              >
                                通过
                              </Button>
                              <Button
                                danger
                                size="small"
                                loading={decidingGateId === gate.id}
                                onClick={() => void handleDecideGate(detail.run.id, gate, false)}
                              >
                                打回
                              </Button>
                            </Space>
                          </Space>
                        ) : null}
                      </Card>
                    );
                  })}
                </Space>
              </div>
            ) : null}

            {detail.artifacts && detail.artifacts.length > 0 ? (
              <div aria-label="关联制品" role="region" style={{ marginTop: 16 }}>
                <Typography.Title level={5} style={{ marginBottom: 8 }}>
                  关联方案与代码制品
                </Typography.Title>
                <List
                  size="small"
                  bordered
                  dataSource={detail.artifacts}
                  renderItem={(artifact: AiArtifact) => (
                    <List.Item>
                      <List.Item.Meta
                        title={
                          <Space wrap>
                            <Tag>{ARTIFACT_KIND[artifact.kind || ''] || artifact.kind || '制品'}</Tag>
                            <span>{artifact.title}</span>
                          </Space>
                        }
                        description={
                          <Space direction="vertical" size={4} style={{ width: '100%' }}>
                            <Space wrap size={12}>
                              {artifact.branch ? (
                                <span>分支：<code>{artifact.branch}</code></span>
                              ) : null}
                              {artifact.commitSha ? (
                                <span>提交：<code>{artifact.commitSha.slice(0, 12)}</code></span>
                              ) : null}
                              {isSafeHttpUrl(artifact.mrUrl) ? (
                                <a
                                  href={artifact.mrUrl.trim()}
                                  target="_blank"
                                  rel="noopener noreferrer"
                                >
                                  查看 Draft PR / MR
                                </a>
                              ) : null}
                            </Space>
                            {artifact.testSummary ? (
                              <Typography.Text
                                type="secondary"
                                style={{
                                  display: 'block',
                                  maxHeight: 160,
                                  overflowY: 'auto',
                                  whiteSpace: 'pre-wrap',
                                  wordBreak: 'break-word',
                                }}
                              >
                                单测摘要：{artifact.testSummary}
                              </Typography.Text>
                            ) : null}
                          </Space>
                        }
                      />
                    </List.Item>
                  )}
                />
              </div>
            ) : null}
          </div>
        ) : null}
      </Drawer>
    </>
  );
}
