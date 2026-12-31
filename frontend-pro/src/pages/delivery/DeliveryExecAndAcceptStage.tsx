import {
  CheckCircleOutlined,
  ExclamationCircleOutlined,
  FolderOpenOutlined,
  PlusOutlined,
  RollbackOutlined,
  SyncOutlined,
} from '@ant-design/icons';
import { Button, Checkbox, Input, message, Select, Space } from 'antd';
import React, { useEffect, useState } from 'react';
import type {
  DeliveryDetail,
  DeliverySpec,
} from '@/services/superwork/deliveryApi';
import { artifactKindLabel, runStatusLabel, stageLabel } from './labels';
import styles from './style.less';

const EXECUTOR_KIND_LABEL: Record<string, string> = {
  'pi-runner': 'Pi 沙箱',
  sidecar: '内置执行器',
  loopforge: '历史沙箱 (LoopForge)',
};

const isSafeHttpUrl = (raw?: string | null): boolean => {
  if (!raw) return false;
  const trimmed = raw.trim();
  if (!/^https?:\/\//i.test(trimmed)) return false;
  try {
    const parsed = new URL(trimmed);
    return (
      (parsed.protocol === 'http:' || parsed.protocol === 'https:') &&
      Boolean(parsed.host)
    );
  } catch {
    return false;
  }
};

interface DeliveryExecAndAcceptStageProps {
  detail: DeliveryDetail;
  activeStep: 5 | 6 | 7;
  busy: boolean;
  onReconcile: () => Promise<void>;
  onPatchSpec: (spec: DeliverySpec) => Promise<void>;
  onAccept: (payload: {
    action: 'ACCEPT' | 'REJECT_TO_EXEC';
    comment?: string;
    prMergedConfirmed?: boolean;
    writebackTitle?: string;
    writebackSummary?: string;
    writebackVisibility?: 'PROJECT' | 'OWNER';
  }) => Promise<void>;
  onOpenProjectSpace: (projectId: number) => void;
  onDeriveNext: () => void;
}

const DeliveryExecAndAcceptStage: React.FC<DeliveryExecAndAcceptStageProps> = ({
  detail,
  activeStep,
  busy,
  onReconcile,
  onPatchSpec,
  onAccept,
  onOpenProjectSpace,
  onDeriveNext,
}) => {
  const [expandedNodeId, setExpandedNodeId] = useState<number | null>(null);
  const [prMerged, setPrMerged] = useState(detail.prMergedConfirmed);
  const [wbTitle, setWbTitle] = useState(
    detail.writebackTitle || `【交付结单】${detail.title}`,
  );
  const [wbSummary, setWbSummary] = useState(
    detail.writebackSummary || detail.spec.goal || detail.title,
  );
  const [wbVisibility, setWbVisibility] = useState<'PROJECT' | 'OWNER'>(
    detail.writebackVisibility === 'OWNER' ? 'OWNER' : 'PROJECT',
  );
  const [rejectComment, setRejectComment] = useState('');

  useEffect(() => {
    setPrMerged(detail.prMergedConfirmed);
    setWbTitle(detail.writebackTitle || `【交付结单】${detail.title}`);
    setWbSummary(detail.writebackSummary || detail.spec.goal || detail.title);
    setWbVisibility(
      detail.writebackVisibility === 'OWNER' ? 'OWNER' : 'PROJECT',
    );
  }, [detail]);

  const criteria = detail.spec.criteria || [];
  const allChecked =
    criteria.length === 0 || criteria.every((c) => c.checked === true);

  const toggleCriterion = async (cid: string, checked: boolean) => {
    const nextCriteria = criteria.map((c) =>
      c.id === cid ? { ...c, checked } : c,
    );
    await onPatchSpec({ ...detail.spec, criteria: nextCriteria });
  };

  if (activeStep === 5) {
    const run = detail.runSnapshot;
    const doc = detail.docDelivery;

    return (
      <section className={styles.card}>
        <div className={styles.headerRow} style={{ marginBottom: 12 }}>
          <div>
            <h2 className={styles.sectionTitle} style={{ margin: 0 }}>
              05 执行与评审产出
            </h2>
            <div className={styles.subText}>
              代码交付走内置编码沙箱（Pi 沙箱，ai/* 分支 + Draft PR）；非代码或未启沙箱走结构化文档交付。
            </div>
          </div>
          {detail.stage === 'EXECUTING' && (
            <Button
              type="primary"
              icon={<SyncOutlined />}
              loading={busy}
              onClick={onReconcile}
            >
              先核对远端状态
            </Button>
          )}
        </div>

        {run ? (
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            {run.hasUnknown && (
              <div
                className={styles.subtleBox}
                style={{ borderColor: 'var(--dw-danger)' }}
              >
                <Space>
                  <ExclamationCircleOutlined
                    style={{ color: 'var(--dw-danger)' }}
                  />
                  <strong>
                    检测到结果未知的节点：系统已诚实暂停，未盲目重跑，请先核对远端仓库/PR 实际状态。
                  </strong>
                </Space>
              </div>
            )}

            <div className={styles.subtleBox}>
              <div style={{ fontWeight: 600 }}>
                运行 {run.runNo || `#${run.runId}`} · 状态：{runStatusLabel(run.status)}
              </div>
              {run.summary && (
                <div className={styles.subText}>{run.summary}</div>
              )}
            </div>

            <div>
              <h3 className={styles.sectionTitle}>执行节点状态</h3>
              {run.nodes.map((n) => (
                <div key={n.id} className={styles.factRow}>
                  <span
                    className={`${styles.dot} ${
                      n.status === 'SUCCEEDED'
                        ? styles.dotOk
                        : n.status === 'UNKNOWN' || n.status === 'FAILED'
                          ? styles.dotDanger
                          : styles.dotAccent
                    }`}
                    style={{ marginTop: 6 }}
                  />
                  <div style={{ flex: 1 }}>
                    <div
                      style={{
                        display: 'flex',
                        justifyContent: 'space-between',
                        gap: 8,
                      }}
                    >
                      <span>
                        <strong>{n.nodeKey}</strong> · {runStatusLabel(n.status)}
                        {(() => {
                          const key = (n.executorKind ?? '').trim().toLowerCase();
                          if (!key || key === 'none') return null;
                          return ` · ${EXECUTOR_KIND_LABEL[key] ?? n.executorKind}`;
                        })()}
                      </span>
                      {(n.outputJson || n.errorMessage) && (
                        <Button
                          type="link"
                          size="small"
                          onClick={() =>
                            setExpandedNodeId(
                              expandedNodeId === n.id ? null : n.id,
                            )
                          }
                        >
                          {expandedNodeId === n.id ? '收起日志' : '展开日志'}
                        </Button>
                      )}
                    </div>
                    {n.errorMessage && (
                      <div
                        style={{
                          fontSize: 12,
                          color: 'var(--dw-danger)',
                          marginTop: 2,
                        }}
                      >
                        {n.errorMessage}
                      </div>
                    )}
                    {expandedNodeId === n.id && n.outputJson && (
                      <pre
                        style={{
                          margin: '8px 0 0',
                          padding: 10,
                          borderRadius: 8,
                          background: 'var(--sw-surface-subtle)',
                          fontSize: 12,
                          overflowX: 'auto',
                        }}
                      >
                        {n.outputJson}
                      </pre>
                    )}
                  </div>
                </div>
              ))}
            </div>

            {run.artifacts.length > 0 && (
              <div>
                <h3 className={styles.sectionTitle}>产出制品与 Draft PR</h3>
                {run.artifacts.map((a) => (
                  <div
                    key={a.id}
                    className={styles.subtleBox}
                    style={{ marginBottom: 8 }}
                  >
                    <div style={{ fontWeight: 500 }}>
                      [{artifactKindLabel(a.kind)}] {a.title || `制品 #${a.id}`}
                    </div>
                    <div className={styles.itemMeta} style={{ marginTop: 4 }}>
                      {a.branch && <span>分支：{a.branch}</span>}
                      {a.mrUrl && isSafeHttpUrl(a.mrUrl) && (
                        <a
                          href={a.mrUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                        >
                          打开 Draft PR
                        </a>
                      )}
                      {a.testSummary && <span>验证：{a.testSummary}</span>}
                    </div>
                  </div>
                ))}
              </div>
            )}
          </Space>
        ) : doc ? (
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <div className={styles.subtleBox}>
              <div style={{ fontWeight: 600 }}>{doc.title}</div>
              <div className={styles.subText}>
                交付模式：{doc.modeLabel}
                {doc.artifactId ? ` · 制品 #${doc.artifactId}` : ''}
              </div>
            </div>
            {doc.sections.map((sec) => (
              <div
                key={`${sec.heading}-${sec.content.slice(0, 32)}`}
                className={styles.subtleBox}
              >
                <div style={{ fontWeight: 600, marginBottom: 6 }}>
                  {sec.heading}
                </div>
                <div
                  style={{
                    whiteSpace: 'pre-wrap',
                    fontSize: 13,
                    lineHeight: 1.7,
                  }}
                >
                  {sec.content}
                </div>
              </div>
            ))}
          </Space>
        ) : (
          <div className={styles.emptyHint}>
            尚未进入执行阶段，请先在阶段 04 完成人工拍板。
          </div>
        )}
      </section>
    );
  }

  if (activeStep === 6) {
    const canAccept =
      detail.capabilities.canWrite && detail.stage === 'IN_ACCEPTANCE';

    return (
      <section className={styles.card}>
        <h2 className={styles.sectionTitle}>06 终验收与结论回写</h2>
        <div className={styles.subText} style={{ marginBottom: 14 }}>
          逐项核对验收标准后确认完结，系统将把结单结论自动回写至项目空间事实层（source_type=ARTIFACT）。
        </div>

        <Space direction="vertical" size={14} style={{ width: '100%' }}>
          <div className={styles.subtleBox}>
            <div style={{ fontWeight: 600, marginBottom: 8 }}>
              逐项验收 Checklist（
              {criteria.filter((c) => c.checked).length}/{criteria.length}）
            </div>
            {criteria.length === 0 ? (
              <div className={styles.subText}>
                本事项未设置额外 Checklist 条目，可直接核对交付物并结单。
              </div>
            ) : (
              criteria.map((c) => (
                <div key={c.id} style={{ padding: '4px 0' }}>
                  <Checkbox
                    checked={c.checked}
                    disabled={!canAccept || busy}
                    onChange={(e) => toggleCriterion(c.id, e.target.checked)}
                  >
                    {c.text}
                  </Checkbox>
                </div>
              ))
            )}
          </div>

          <div className={styles.subtleBox}>
            <Checkbox
              checked={prMerged}
              disabled={!canAccept || busy}
              onChange={(e) => setPrMerged(e.target.checked)}
            >
              我已人工核对并确认相关 Draft PR / 交付物已合入或归档（系统绝不自动合并主干）
            </Checkbox>
          </div>

          <div className={styles.subtleBox}>
            <div style={{ fontWeight: 600, marginBottom: 8 }}>
              自动回写至项目空间的结论卡片
            </div>
            <Space direction="vertical" size={8} style={{ width: '100%' }}>
              <Input
                value={wbTitle}
                disabled={!canAccept || busy}
                onChange={(e) => setWbTitle(e.target.value)}
                placeholder="回写事实标题"
              />
              <Input.TextArea
                rows={3}
                value={wbSummary}
                disabled={!canAccept || busy}
                onChange={(e) => setWbSummary(e.target.value)}
                placeholder="回写事实摘要与最终结论"
              />
              <Select
                style={{ width: 220 }}
                value={wbVisibility}
                disabled={!canAccept || busy}
                onChange={setWbVisibility}
                options={[
                  { value: 'PROJECT', label: '项目共享（PROJECT）' },
                  { value: 'OWNER', label: '仅本人可见（OWNER）' },
                ]}
              />
            </Space>
          </div>

          {canAccept && (
            <Space direction="vertical" size={10} style={{ width: '100%' }}>
              <Input
                value={rejectComment}
                disabled={busy}
                onChange={(e) => setRejectComment(e.target.value)}
                placeholder="如需打回返工，请填写返工原因"
              />
              <Space wrap>
                <Button
                  type="primary"
                  icon={<CheckCircleOutlined />}
                  loading={busy}
                  disabled={!allChecked}
                  onClick={() =>
                    onAccept({
                      action: 'ACCEPT',
                      prMergedConfirmed: prMerged,
                      writebackTitle: wbTitle.trim(),
                      writebackSummary: wbSummary.trim(),
                      writebackVisibility: wbVisibility,
                    })
                  }
                >
                  确认终验收并回写项目空间
                </Button>
                <Button
                  danger
                  icon={<RollbackOutlined />}
                  loading={busy}
                  onClick={() => {
                    if (!rejectComment.trim()) {
                      message.warning('打回返工请填写原因');
                      return;
                    }
                    onAccept({
                      action: 'REJECT_TO_EXEC',
                      comment: rejectComment.trim(),
                    });
                  }}
                >
                  验收不通过，打回返工
                </Button>
              </Space>
              {!allChecked && (
                <div className={styles.subText}>
                  请先逐项勾选全部验收标准（Checklist）后再提交终验收。
                </div>
              )}
            </Space>
          )}
        </Space>
      </section>
    );
  }

  return (
    <section className={styles.card}>
      <h2 className={styles.sectionTitle}>07 归档与复盘</h2>
      {detail.stage === 'CLOSED' ? (
        <Space direction="vertical" size={14} style={{ width: '100%' }}>
          <div className={styles.subtleBox}>
            <div style={{ fontWeight: 600 }}>
              {detail.itemNo} 已闭环归档
              {detail.writtenFactId
                ? ` · 已回写项目事实 #${detail.writtenFactId}`
                : ''}
            </div>
            <div style={{ marginTop: 6, fontSize: 13 }}>
              {detail.writebackTitle || detail.title}
            </div>
            {detail.writebackSummary && (
              <div
                className={styles.subText}
                style={{ whiteSpace: 'pre-wrap', marginTop: 6 }}
              >
                {detail.writebackSummary}
              </div>
            )}
          </div>
          <Space wrap>
            <Button
              icon={<FolderOpenOutlined />}
              onClick={() => onOpenProjectSpace(detail.projectId)}
            >
              前往项目空间查看回写事实
            </Button>
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={onDeriveNext}
            >
              基于此结果派生后续事项
            </Button>
          </Space>
        </Space>
      ) : (
        <div className={styles.emptyHint}>
          当前状态为 {stageLabel(detail.stage)}，完成终验收后将自动归档并支持一键派生后续事项。
        </div>
      )}
    </section>
  );
};

export default DeliveryExecAndAcceptStage;
