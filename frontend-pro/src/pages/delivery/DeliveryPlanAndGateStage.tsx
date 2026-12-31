import { CheckOutlined, EditOutlined, RollbackOutlined } from '@ant-design/icons';
import { Button, Input, message, Space } from 'antd';
import React, { useEffect, useState } from 'react';
import type { DeliveryDetail } from '@/services/superwork/deliveryApi';
import { stageLabel } from './labels';
import styles from './style.less';

interface DeliveryPlanAndGateStageProps {
  detail: DeliveryDetail;
  activeStep: 3 | 4;
  busy: boolean;
  onGeneratePlan: () => Promise<void>;
  onUpdatePlan: (payload: { summary: string; tests: string }) => Promise<void>;
  onGate: (
    action: 'APPROVE' | 'REJECT_TO_CLARIFY' | 'REJECT_TO_PLAN',
    comment?: string,
  ) => Promise<void>;
}

const DeliveryPlanAndGateStage: React.FC<DeliveryPlanAndGateStageProps> = ({
  detail,
  activeStep,
  busy,
  onGeneratePlan,
  onUpdatePlan,
  onGate,
}) => {
  const versions = detail.planVersions || [];
  const [selectedVer, setSelectedVer] = useState<number>(
    versions.length > 0 ? versions[versions.length - 1].version : 1,
  );
  const [editing, setEditing] = useState(false);
  const [editSummary, setEditSummary] = useState('');
  const [editTests, setEditTests] = useState('');
  const [gateComment, setGateComment] = useState('');

  useEffect(() => {
    if (versions.length > 0) {
      setSelectedVer(versions[versions.length - 1].version);
    }
    setEditing(false);
  }, [detail.id, versions.length]);

  const latestPlan =
    versions.length > 0 ? versions[versions.length - 1] : null;

  const currentPlan =
    versions.find((v) => v.version === selectedVer) || latestPlan;

  const isLatestVersion =
    currentPlan && latestPlan && currentPlan.version === latestPlan.version;

  const canGeneratePlan =
    detail.capabilities.canWrite &&
    ['DRAFT', 'CLARIFYING', 'PLANNING', 'WAITING_APPROVAL'].includes(
      detail.stage,
    );

  const canInlineEdit =
    detail.capabilities.canWrite &&
    isLatestVersion &&
    (detail.stage === 'PLANNING' || detail.stage === 'WAITING_APPROVAL');

  const startInlineEdit = () => {
    if (!currentPlan) return;
    setEditSummary(currentPlan.summary);
    setEditTests(currentPlan.tests);
    setEditing(true);
  };

  const handleSaveInline = async () => {
    if (!editSummary.trim()) {
      message.warning('方案摘要不能为空');
      return;
    }
    await onUpdatePlan({
      summary: editSummary.trim(),
      tests: editTests.trim(),
    });
    setEditing(false);
  };

  const handleGateAction = async (
    action: 'APPROVE' | 'REJECT_TO_CLARIFY' | 'REJECT_TO_PLAN',
  ) => {
    if (action !== 'APPROVE' && !gateComment.trim()) {
      message.warning('打回必须填写审核意见');
      return;
    }
    await onGate(action, gateComment.trim());
    setGateComment('');
  };

  if (activeStep === 3) {
    return (
      <section className={styles.card}>
        <div className={styles.headerRow} style={{ marginBottom: 12 }}>
          <div>
            <h2 className={styles.sectionTitle} style={{ margin: 0 }}>
              03 方案设计（共 {versions.length} 版）
            </h2>
            <div className={styles.subText}>
              每版方案均绑定已验证的 PROJECT 共享事实锚点与影响面回退路径。
            </div>
          </div>
          <Space>
            {versions.length > 1 && (
              <div className={styles.segment}>
                {versions.map((v) => (
                  <button
                    key={v.version}
                    type="button"
                    className={`${styles.segmentBtn} ${
                      selectedVer === v.version ? styles.segmentBtnActive : ''
                    }`}
                    onClick={() => {
                      setSelectedVer(v.version);
                      setEditing(false);
                    }}
                  >
                    v{v.version}
                  </button>
                ))}
              </div>
            )}
            {canGeneratePlan && (
              <Button loading={busy} onClick={onGeneratePlan}>
                生成新版方案
              </Button>
            )}
          </Space>
        </div>

        {!currentPlan ? (
          <div className={styles.emptyHint}>
            尚未生成方案，请先绑定至少 1 条项目共享事实后点击「生成新版方案」。
          </div>
        ) : (
          <Space direction="vertical" size={14} style={{ width: '100%' }}>
            <div className={styles.subtleBox}>
              <div className={styles.headerRow}>
                <span style={{ fontWeight: 600 }}>
                  方案 v{currentPlan.version}（第 {currentPlan.round} 轮）
                </span>
                {canInlineEdit && !editing && (
                  <Button
                    size="small"
                    icon={<EditOutlined />}
                    onClick={startInlineEdit}
                  >
                    行内微调
                  </Button>
                )}
              </div>

              {editing ? (
                <Space
                  direction="vertical"
                  size={8}
                  style={{ width: '100%', marginTop: 10 }}
                >
                  <Input.TextArea
                    rows={3}
                    value={editSummary}
                    onChange={(e) => setEditSummary(e.target.value)}
                  />
                  <Input.TextArea
                    rows={2}
                    value={editTests}
                    onChange={(e) => setEditTests(e.target.value)}
                    placeholder="验证与测试计划"
                  />
                  <Space>
                    <Button
                      type="primary"
                      size="small"
                      loading={busy}
                      onClick={handleSaveInline}
                    >
                      保存微调
                    </Button>
                    <Button size="small" onClick={() => setEditing(false)}>
                      取消
                    </Button>
                  </Space>
                </Space>
              ) : (
                <p style={{ margin: '8px 0 0', fontSize: 13, lineHeight: 1.7 }}>
                  {currentPlan.summary}
                </p>
              )}

              <div className={styles.itemMeta} style={{ marginTop: 10 }}>
                <span>
                  来源锚点：
                  {currentPlan.factIds.map((fid) => `[fact:${fid}]`).join(' ')}
                </span>
                {currentPlan.artifactId && (
                  <span>方案制品 #{currentPlan.artifactId}</span>
                )}
              </div>
            </div>

            <div>
              <h3 className={styles.sectionTitle}>实施清单</h3>
              {currentPlan.changes.map((c) => (
                <div
                  key={`${c.target}-${c.action}-${c.reason}`}
                  className={styles.factRow}
                >
                  <span className={`${styles.dot} ${styles.dotAccent}`} style={{ marginTop: 6 }} />
                  <div>
                    <div style={{ fontWeight: 500 }}>{c.target}</div>
                    <div className={styles.subText} style={{ marginTop: 2 }}>
                      {c.action} · {c.reason}
                    </div>
                  </div>
                </div>
              ))}
            </div>

            <div>
              <h3 className={styles.sectionTitle}>影响面与回退策略</h3>
              {currentPlan.impacts.map((imp) => (
                <div
                  key={`${imp.area}-${imp.risk}-${imp.rollback}`}
                  className={styles.factRow}
                >
                  <span className={`${styles.dot} ${styles.dotWarn}`} style={{ marginTop: 6 }} />
                  <div>
                    <div style={{ fontWeight: 500 }}>{imp.area}</div>
                    <div className={styles.subText} style={{ marginTop: 2 }}>
                      影响：{imp.risk} ｜ 回退：{imp.rollback}
                    </div>
                  </div>
                </div>
              ))}
            </div>

            {!editing && (
              <div className={styles.subtleBox}>
                <div style={{ fontSize: 12, color: 'var(--sw-text-secondary)' }}>
                  验证与测试计划
                </div>
                <div style={{ marginTop: 4, fontSize: 13 }}>
                  {currentPlan.tests}
                </div>
              </div>
            )}
          </Space>
        )}
      </section>
    );
  }

  return (
    <section className={styles.card}>
      <h2 className={styles.sectionTitle}>04 人工拍板闸门（Plan Gate）</h2>
      <div className={styles.subText} style={{ marginBottom: 14 }}>
        严守自动化硬边界：只有有权成员人工拍板后才会进入执行；代码交付严格锁死 ai/* 分支与 Draft PR，绝不自动合并主干。
      </div>

      {latestPlan ? (
        <div className={styles.subtleBox} style={{ marginBottom: 14 }}>
          <div style={{ fontWeight: 600 }}>
            待审批方案：v{latestPlan.version}（第 {latestPlan.round} 轮）
          </div>
          <div style={{ marginTop: 6, fontSize: 13, lineHeight: 1.6 }}>
            {latestPlan.summary}
          </div>
          <div className={styles.itemMeta} style={{ marginTop: 8 }}>
            <span>
              证据锚点：
              {latestPlan.factIds.map((fid) => `[fact:${fid}]`).join(' ')}
            </span>
          </div>
        </div>
      ) : (
        <div className={styles.emptyHint}>请先在阶段 03 生成方案。</div>
      )}

      {detail.stage === 'WAITING_APPROVAL' ? (
        detail.capabilities.canApprove ? (
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <Input.TextArea
              rows={3}
              value={gateComment}
              disabled={busy}
              onChange={(e) => setGateComment(e.target.value)}
              placeholder="填写拍板说明或打回修改意见（打回时必填）"
            />
            <Space wrap>
              <Button
                type="primary"
                icon={<CheckOutlined />}
                loading={busy}
                onClick={() => handleGateAction('APPROVE')}
              >
                批准执行
              </Button>
              <Button
                icon={<RollbackOutlined />}
                loading={busy}
                onClick={() => handleGateAction('REJECT_TO_PLAN')}
              >
                打回改方案
              </Button>
              <Button
                danger
                icon={<RollbackOutlined />}
                loading={busy}
                onClick={() => handleGateAction('REJECT_TO_CLARIFY')}
              >
                退回澄清
              </Button>
            </Space>
          </Space>
        ) : (
          <div className={styles.subtleBox}>
            等待指定审批人（{detail.approverName || '项目管理者'}）拍板放行。
          </div>
        )
      ) : (
        <div className={styles.subtleBox}>
          当前阶段为 {stageLabel(detail.stage)}，可在右侧迭代谱系查看历史拍板结论。
        </div>
      )}
    </section>
  );
};

export default DeliveryPlanAndGateStage;
