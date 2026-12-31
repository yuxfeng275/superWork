import {
  ArrowLeftOutlined,
  HistoryOutlined,
  StopOutlined,
} from '@ant-design/icons';
import { history } from '@umijs/max';
import { Button, Checkbox, Input, Modal, message, Space, Spin, Tag, Typography } from 'antd';
import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  DeliveryApiError,
  type DeliveryDetail,
  type DeliverySpec,
  deliveryApi,
} from '@/services/superwork/deliveryApi';
import DeliveryEarlyStages from './DeliveryEarlyStages';
import DeliveryExecAndAcceptStage from './DeliveryExecAndAcceptStage';
import DeliveryPlanAndGateStage from './DeliveryPlanAndGateStage';
import {
  STAGE_TAG_COLOR,
  auditActionLabel,
  roundStatusLabel,
  stageLabel,
} from './labels';
import styles from './style.less';

const STEPS = [
  { num: 1 as const, label: '01 想法' },
  { num: 2 as const, label: '02 澄清' },
  { num: 3 as const, label: '03 方案' },
  { num: 4 as const, label: '04 拍板' },
  { num: 5 as const, label: '05 执行' },
  { num: 6 as const, label: '06 验收' },
  { num: 7 as const, label: '07 归档' },
];

const STAGE_STEP_MAP: Record<string, 1 | 2 | 3 | 4 | 5 | 6 | 7> = {
  DRAFT: 1,
  CLARIFYING: 2,
  PLANNING: 3,
  WAITING_APPROVAL: 4,
  EXECUTING: 5,
  IN_ACCEPTANCE: 6,
  CLOSED: 7,
  ABANDONED: 7,
};
const stageToStep = (stage: string): 1 | 2 | 3 | 4 | 5 | 6 | 7 =>
  STAGE_STEP_MAP[stage] ?? 1;

interface DeliveryDetailViewProps {
  itemId: number;
}

const EXECUTING_POLL_INTERVAL_MS = 15_000;

const DeliveryDetailView: React.FC<DeliveryDetailViewProps> = ({ itemId }) => {
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [detail, setDetail] = useState<DeliveryDetail | null>(null);
  const [activeStep, setActiveStep] = useState<1 | 2 | 3 | 4 | 5 | 6 | 7>(1);
  const [auditOpen, setAuditOpen] = useState(false);
  const [closeOpen, setCloseOpen] = useState(false);
  const [closeReason, setCloseReason] = useState('');
  const [pageVisible, setPageVisible] = useState(
    () => typeof document === 'undefined' || document.visibilityState !== 'hidden',
  );

  const seqRef = useRef(0);
  const abortRef = useRef<AbortController | null>(null);
  const activeItemIdRef = useRef(itemId);
  const busyRef = useRef(false);
  const loadingRef = useRef(true);
  const pollingRef = useRef(false);
  const modalOpenRef = useRef(false);
  activeItemIdRef.current = itemId;
  loadingRef.current = loading;
  modalOpenRef.current = auditOpen || closeOpen;

  useEffect(() => {
    if (typeof document === 'undefined') return undefined;
    const onVisibilityChange = () => {
      setPageVisible(document.visibilityState !== 'hidden');
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => document.removeEventListener('visibilitychange', onVisibilityChange);
  }, []);

  const loadDetail = useCallback(
    (syncStep = false, silent = false) => {
      abortRef.current?.abort();
      const controller = new AbortController();
      abortRef.current = controller;
      const seq = ++seqRef.current;
      const targetId = itemId;

      if (silent) {
        pollingRef.current = true;
      } else {
        pollingRef.current = false;
        setLoading(true);
      }
      deliveryApi
        .getDetail(targetId, controller.signal)
        .then((res) => {
          if (controller.signal.aborted || seq !== seqRef.current || activeItemIdRef.current !== targetId) return;
          setDetail(res);
          if (syncStep) setActiveStep(stageToStep(res.stage));
        })
        .catch((err) => {
          if (
            !silent &&
            !controller.signal.aborted &&
            seq === seqRef.current &&
            activeItemIdRef.current === targetId
          ) {
            message.error(err instanceof Error ? err.message : '加载交付详情失败');
          }
        })
        .finally(() => {
          if (silent) {
            if (seq === seqRef.current) pollingRef.current = false;
            return;
          }
          if (!controller.signal.aborted && seq === seqRef.current && activeItemIdRef.current === targetId) {
            setLoading(false);
          }
        });
    },
    [itemId],
  );

  useEffect(() => {
    setDetail(null);
    loadDetail(true);
    return () => {
      abortRef.current?.abort();
      pollingRef.current = false;
    };
  }, [loadDetail]);

  const isExecuting = detail?.stage === 'EXECUTING';
  useEffect(() => {
    if (!isExecuting || busy || auditOpen || closeOpen || !pageVisible) {
      return undefined;
    }
    const timer = window.setInterval(() => {
      if (
        (typeof document !== 'undefined' && document.visibilityState === 'hidden') ||
        busyRef.current ||
        loadingRef.current ||
        pollingRef.current ||
        modalOpenRef.current
      ) {
        return;
      }
      loadDetail(false, true);
    }, EXECUTING_POLL_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, [isExecuting, busy, auditOpen, closeOpen, pageVisible, loadDetail]);

  const runMutation = async (
    fn: () => Promise<DeliveryDetail>,
    successMsg?: string,
    syncStep = true,
  ): Promise<boolean> => {
    if (busyRef.current) return false;
    busyRef.current = true;
    setBusy(true);
    const targetId = activeItemIdRef.current;
    abortRef.current?.abort();
    pollingRef.current = false;
    seqRef.current += 1;
    try {
      const next = await fn();
      if (activeItemIdRef.current !== targetId) return false;
      setDetail(next);
      if (syncStep) {
        setActiveStep(stageToStep(next.stage));
      }
      if (successMsg) message.success(successMsg);
      return true;
    } catch (err) {
      if (activeItemIdRef.current !== targetId) return false;
      if (err instanceof DeliveryApiError && err.status === 409) {
        message.warning('数据已被更新，正在同步最新版本');
        loadDetail(true);
      } else {
        message.error(err instanceof Error ? err.message : '操作失败');
      }
      return false;
    } finally {
      busyRef.current = false;
      if (activeItemIdRef.current === targetId) {
        setBusy(false);
      }
    }
  };

  const handleToggleFact = async (factId: number, checked: boolean) => {
    if (!detail) return;
    const nextIds = checked
      ? Array.from(new Set([...detail.boundFactIds, factId]))
      : detail.boundFactIds.filter((id) => id !== factId);
    await runMutation(
      () =>
        deliveryApi.patch(detail.id, {
          version: detail.version,
          boundFactIds: nextIds,
        }),
      checked ? `已绑定事实 #${factId}` : `已取消绑定事实 #${factId}`,
      false,
    );
  };

  const handlePatch = async (payload: {
    title?: string;
    description?: string;
    templateCode?: string;
    repoId?: number | null;
    clearRepo?: boolean;
    approverUserId?: number | null;
    clearApprover?: boolean;
    spec?: DeliverySpec;
  }): Promise<boolean> => {
    if (!detail) return false;
    return runMutation(
      () => deliveryApi.patch(detail.id, { version: detail.version, ...payload }),
      '已保存',
      false,
    );
  };

  const handleClarify = async (content: string, referencedFactIds: number[]) => {
    if (!detail) return;
    await runMutation(
      () => deliveryApi.clarify(detail.id, { version: detail.version, content, referencedFactIds }),
      undefined,
      true,
    );
  };

  const handleGeneratePlan = async () => {
    if (!detail) return;
    await runMutation(
      () => deliveryApi.generatePlan(detail.id, { version: detail.version }),
      '已生成方案并提交人工拍板',
      true,
    );
  };

  const handleUpdatePlan = async (payload: { summary: string; tests: string }) => {
    if (!detail) return;
    await runMutation(
      () => deliveryApi.updatePlan(detail.id, { version: detail.version, ...payload }),
      '方案微调已保存',
      false,
    );
  };

  const handleGate = async (action: 'APPROVE' | 'REJECT_TO_CLARIFY' | 'REJECT_TO_PLAN', comment?: string) => {
    if (!detail) return;
    await runMutation(
      () => deliveryApi.gate(detail.id, { version: detail.version, action, comment }),
      action === 'APPROVE' ? '已人工拍板放行' : '已打回并保留本轮谱系',
      true,
    );
  };

  const handleReconcile = async () => {
    if (!detail || busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    const targetId = activeItemIdRef.current;
    abortRef.current?.abort();
    pollingRef.current = false;
    seqRef.current += 1;
    try {
      const res = await deliveryApi.reconcile(detail.id);
      if (activeItemIdRef.current !== targetId) return;
      setDetail(res.detail);
      if (res.advancedToAcceptance) {
        setActiveStep(6);
      }
      if (res.hasUnknown) {
        message.warning(res.message);
      } else {
        message.info(res.message);
      }
    } catch (err) {
      if (activeItemIdRef.current !== targetId) return;
      if (err instanceof DeliveryApiError && err.status === 409) {
        message.warning('数据已被更新，正在同步最新版本');
        loadDetail(true);
      } else {
        message.error(err instanceof Error ? err.message : '远端对账失败');
      }
    } finally {
      busyRef.current = false;
      if (activeItemIdRef.current === targetId) {
        setBusy(false);
      }
    }
  };

  const handleAccept = async (payload: {
    action: 'ACCEPT' | 'REJECT_TO_EXEC';
    comment?: string;
    prMergedConfirmed?: boolean;
    writebackTitle?: string;
    writebackSummary?: string;
    writebackVisibility?: 'PROJECT' | 'OWNER';
  }) => {
    if (!detail) return;
    await runMutation(
      () =>
        deliveryApi.accept(detail.id, {
          version: detail.version,
          ...payload,
        }),
      payload.action === 'ACCEPT'
        ? '终验收完成，结论已自动回写至项目空间'
        : '已打回返工',
      true,
    );
  };

  const handleCloseConfirm = async () => {
    if (!detail || !closeReason.trim()) {
      message.warning('请填写关闭/废弃原因');
      return;
    }
    await runMutation(
      () =>
        deliveryApi.close(detail.id, {
          version: detail.version,
          reason: closeReason.trim(),
        }),
      '交付事项已关闭/废弃',
      true,
    );
    setCloseOpen(false);
    setCloseReason('');
  };

  if (loading && !detail) {
    return (
      <div className={`sw-page sw-delivery ${styles.deliveryPage}`}>
        <div className={styles.container}>
          <div className={styles.card} style={{ textAlign: 'center', padding: 48 }}>
            <Spin />
          </div>
        </div>
      </div>
    );
  }

  if (!detail) {
    return (
      <div className={`sw-page sw-delivery ${styles.deliveryPage}`}>
        <div className={styles.container}>
          <div className={styles.card}>
            <div className={styles.emptyHint}>未找到该交付事项或无访问权限</div>
            <div style={{ textAlign: 'center' }}>
              <Button onClick={() => history.push('/delivery')}>返回交付列表</Button>
            </div>
          </div>
        </div>
      </div>
    );
  }

  const currentStageStep = stageToStep(detail.stage);
  const canCloseItem =
    detail.capabilities.canWrite &&
    detail.stage !== 'CLOSED' &&
    detail.stage !== 'ABANDONED';
  const canModifyFacts =
    canCloseItem &&
    ['DRAFT', 'CLARIFYING', 'PLANNING'].includes(detail.stage);

  return (
    <div className={`sw-page sw-delivery ${styles.deliveryPage}`}>
      <div className="sw-page-header">
        <div>
          <div className={styles.detailMetaRow}>
            <Button
              size="small"
              icon={<ArrowLeftOutlined />}
              onClick={() => history.push('/delivery')}
            >
              返回列表
            </Button>
            <span className={styles.itemNo}>{detail.itemNo}</span>
            <Tag
              color={STAGE_TAG_COLOR[detail.stage] || 'default'}
              style={{ margin: 0 }}
            >
              {stageLabel(detail.stage)}
            </Tag>
            <Typography.Text type="secondary" style={{ fontSize: 13 }}>
              {detail.projectName} · 第 {detail.currentRound} 轮
            </Typography.Text>
          </div>
          <Typography.Title level={2}>{detail.title}</Typography.Title>
        </div>
        <Space wrap>
          <Button
            icon={<HistoryOutlined />}
            onClick={() => setAuditOpen(true)}
          >
            全流程审计（{detail.auditLog.length}）
          </Button>
          {canCloseItem && (
            <Button
              danger
              icon={<StopOutlined />}
              onClick={() => setCloseOpen(true)}
            >
              关闭/废弃
            </Button>
          )}
        </Space>
      </div>

      <div className={styles.container}>
        <section className={styles.card}>
          <div className={styles.stepper} role="tablist" aria-label="7阶段交付进度">
            {STEPS.map((s) => {
              const active = activeStep === s.num;
              const done = s.num < currentStageStep;
              return (
                <button
                  key={s.num}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  className={`${styles.stepBtn} ${
                    active ? styles.stepBtnActive : done ? styles.stepBtnDone : ''
                  }`}
                  onClick={() => setActiveStep(s.num)}
                >
                  <div className={styles.stepNum}>
                    {done ? '已完成' : s.num === currentStageStep ? '当前阶段' : '待进入'}
                  </div>
                  <div className={styles.stepName}>{s.label}</div>
                </button>
              );
            })}
          </div>
        </section>

        <div className={styles.detailGrid}>
          <div>
            {(activeStep === 1 || activeStep === 2) && (
              <DeliveryEarlyStages
                detail={detail}
                activeStep={activeStep}
                busy={busy}
                onPatch={handlePatch}
                onClarify={handleClarify}
                onGeneratePlan={handleGeneratePlan}
              />
            )}
            {(activeStep === 3 || activeStep === 4) && (
              <DeliveryPlanAndGateStage
                detail={detail}
                activeStep={activeStep}
                busy={busy}
                onGeneratePlan={handleGeneratePlan}
                onUpdatePlan={handleUpdatePlan}
                onGate={handleGate}
              />
            )}
            {(activeStep === 5 || activeStep === 6 || activeStep === 7) && (
              <DeliveryExecAndAcceptStage
                detail={detail}
                activeStep={activeStep}
                busy={busy}
                onReconcile={handleReconcile}
                onPatchSpec={async (spec) => {
                  await handlePatch({ spec });
                }}
                onAccept={handleAccept}
                onOpenProjectSpace={(pid) => history.push(`/project-space/${pid}`)}
                onDeriveNext={() =>
                  history.push(
                    `/delivery?projectId=${detail.projectId}&new=1&deriveFrom=${encodeURIComponent(detail.itemNo)}`,
                  )
                }
              />
            )}
          </div>

          <aside className={styles.rail} aria-label="右侧常驻信息轨">
            <section className={styles.card}>
              <h3 className={styles.sectionTitle}>角色与配置</h3>
              <div className={styles.subText}>发起人：{detail.ownerName}</div>
              <div className={styles.subText}>
                拍板人：{detail.approverName || '项目管理者 / 写权限成员'}
              </div>
              <div className={styles.subText}>
                代码仓：{detail.repoName || '未绑定（草稿 / 非代码模式）'}
              </div>
            </section>

            <section className={styles.card}>
              <h3 className={styles.sectionTitle}>
                项目共享事实（已绑 {detail.boundFactIds.length}）
              </h3>
              <div className={styles.subText} style={{ marginBottom: 8 }}>
                仅列出本项目 PROJECT 级可共享事实，私有与机密内容已自动隔离。
              </div>
              {detail.shareableFacts.length === 0 ? (
                <div className={styles.emptyHint} style={{ padding: '10px 0' }}>
                  当前项目暂无共享事实
                </div>
              ) : (
                detail.shareableFacts.map((f) => {
                  const checked = detail.boundFactIds.includes(f.id);
                  return (
                    <div key={f.id} className={styles.factRow}>
                      <Checkbox
                        checked={checked}
                        disabled={!canModifyFacts || busy}
                        onChange={(e) => handleToggleFact(f.id, e.target.checked)}
                      >
                        <span style={{ fontWeight: 500 }}>
                          [fact:{f.id}] {f.title || '无标题事实'}
                        </span>
                      </Checkbox>
                    </div>
                  );
                })
              )}
            </section>

            <section className={styles.card}>
              <h3 className={styles.sectionTitle}>
                迭代谱系（{detail.rounds.length} 轮）
              </h3>
              {detail.rounds.map((r) => (
                <div key={r.round} className={styles.factRow}>
                  <span
                    className={`${styles.dot} ${
                      r.status === 'CLOSED' || r.status === 'APPROVED'
                        ? styles.dotOk
                        : r.status === 'REJECTED' || r.status === 'ACCEPT_REJECTED'
                          ? styles.dotDanger
                          : styles.dotAccent
                    }`}
                    style={{ marginTop: 6 }}
                  />
                  <div>
                    <div style={{ fontWeight: 500 }}>
                      第 {r.round} 轮 · {roundStatusLabel(r.status)}
                    </div>
                    {r.comment && (
                      <div className={styles.subText} style={{ marginTop: 2 }}>
                        {r.comment}
                      </div>
                    )}
                  </div>
                </div>
              ))}
            </section>

            <section className={styles.card}>
              <h3 className={styles.sectionTitle}>最近动态</h3>
              {detail.auditLog.slice(-4).reverse().map((a) => (
                <div
                  key={`${a.at}-${a.actorId}-${a.action}-${a.detail}`}
                  className={styles.factRow}
                >
                  <div>
                    <div style={{ fontSize: 12, fontWeight: 500 }}>
                      {a.actorName} · {a.detail}
                    </div>
                    <div className={styles.subText} style={{ fontSize: 11 }}>
                      {a.at?.slice(0, 19).replace('T', ' ')}
                    </div>
                  </div>
                </div>
              ))}
            </section>
          </aside>
        </div>
      </div>

      <Modal
        open={auditOpen}
        rootClassName={styles.dwPortal}
        title={`${detail.itemNo} 全流程审计时间轴`}
        footer={null}
        width="min(680px, 100vw)"
        onCancel={() => setAuditOpen(false)}
      >
        {detail.auditLog.map((a) => (
          <div
            key={`${a.at}-${a.actorId}-${a.action}-${a.detail}`}
            className={styles.factRow}
          >
            <span className={`${styles.dot} ${styles.dotAccent}`} style={{ marginTop: 6 }} />
            <div>
              <div style={{ fontWeight: 500 }}>
                {a.actorName} · {auditActionLabel(a.action)}
              </div>
              <div style={{ fontSize: 13, marginTop: 2 }}>{a.detail}</div>
              <div className={styles.subText} style={{ fontSize: 11 }}>
                {a.at?.slice(0, 19).replace('T', ' ')}
              </div>
            </div>
          </div>
        ))}
      </Modal>

      <Modal
        open={closeOpen}
        rootClassName={styles.dwPortal}
        title="关闭/废弃交付事项"
        okText="确认关闭"
        okButtonProps={{ danger: true, loading: busy }}
        width="min(520px, 100vw)"
        onOk={handleCloseConfirm}
        onCancel={() => setCloseOpen(false)}
      >
        <div className={styles.subText} style={{ marginBottom: 10 }}>
          关闭后将保留全部历史轮次与审计记录，但不可继续编辑。
        </div>
        <Input.TextArea
          rows={3}
          value={closeReason}
          onChange={(e) => setCloseReason(e.target.value)}
          placeholder="请填写关闭或废弃原因（必填）"
        />
      </Modal>
    </div>
  );
};

export default DeliveryDetailView;
