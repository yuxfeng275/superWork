import { DeleteOutlined, PlusOutlined, SendOutlined } from '@ant-design/icons';
import { Button, Input, message, Select, Space } from 'antd';
import React, { useEffect, useState } from 'react';
import type {
  DeliveryDetail,
  DeliverySpec,
  SpecCriterion,
} from '@/services/superwork/deliveryApi';
import styles from './style.less';

interface DeliveryEarlyStagesProps {
  detail: DeliveryDetail;
  activeStep: 1 | 2;
  busy: boolean;
  onPatch: (payload: {
    title?: string;
    description?: string;
    templateCode?: string;
    repoId?: number | null;
    clearRepo?: boolean;
    approverUserId?: number | null;
    clearApprover?: boolean;
    spec?: DeliverySpec;
  }) => Promise<boolean>;
  onClarify: (content: string, referencedFactIds: number[]) => Promise<void>;
  onGeneratePlan: () => Promise<void>;
}

const TEMPLATE_OPTIONS = [
  { value: 'CODE_BACKEND', label: '后端代码交付' },
  { value: 'CODE_FRONTEND', label: '前端代码交付' },
  { value: 'BUGFIX', label: '缺陷修复交付' },
  { value: 'DOC_PLAN', label: '非代码方案/文档' },
];

const DeliveryEarlyStages: React.FC<DeliveryEarlyStagesProps> = ({
  detail,
  activeStep,
  busy,
  onPatch,
  onClarify,
  onGeneratePlan,
}) => {
  const canEdit =
    detail.capabilities.canWrite &&
    detail.stage !== 'CLOSED' &&
    detail.stage !== 'ABANDONED';

  const [title, setTitle] = useState(detail.title);
  const [description, setDescription] = useState(detail.description || '');
  const [templateCode, setTemplateCode] = useState(detail.templateCode);
  const [repoId, setRepoId] = useState<number | undefined>(
    detail.repoId ?? undefined,
  );
  const [approverUserId, setApproverUserId] = useState<number | undefined>(
    detail.approverUserId ?? undefined,
  );

  const [goal, setGoal] = useState(detail.spec.goal || '');
  const [inScopeText, setInScopeText] = useState(
    (detail.spec.inScope || []).join('\n'),
  );
  const [outScopeText, setOutScopeText] = useState(
    (detail.spec.outScope || []).join('\n'),
  );
  const [criteria, setCriteria] = useState<SpecCriterion[]>(
    detail.spec.criteria || [],
  );
  const [newCriterion, setNewCriterion] = useState('');
  const [chatInput, setChatInput] = useState('');

  useEffect(() => {
    setTitle(detail.title);
    setDescription(detail.description || '');
    setTemplateCode(detail.templateCode);
    setRepoId(detail.repoId ?? undefined);
    setApproverUserId(detail.approverUserId ?? undefined);
    setGoal(detail.spec.goal || '');
    setInScopeText((detail.spec.inScope || []).join('\n'));
    setOutScopeText((detail.spec.outScope || []).join('\n'));
    setCriteria(detail.spec.criteria || []);
  }, [detail]);

  const handleSaveBasic = async () => {
    if (!title.trim()) {
      message.warning('标题不能为空');
      return;
    }
    await onPatch({
      title: title.trim(),
      description: description.trim(),
      templateCode,
      repoId: repoId ?? null,
      clearRepo: repoId === undefined,
      approverUserId: approverUserId ?? null,
      clearApprover: approverUserId === undefined,
    });
  };

  const handleSaveSpec = async (
    overrideCriteria?: SpecCriterion[],
  ): Promise<boolean> => {
    const nextSpec: DeliverySpec = {
      goal: goal.trim(),
      inScope: inScopeText
        .split('\n')
        .map((s) => s.trim())
        .filter(Boolean),
      outScope: outScopeText
        .split('\n')
        .map((s) => s.trim())
        .filter(Boolean),
      criteria: overrideCriteria ?? criteria,
      frozen: detail.spec.frozen,
    };
    return onPatch({ spec: nextSpec });
  };

  const handleAddCriterion = async () => {
    const text = newCriterion.trim();
    if (!text || busy) return;
    const prev = criteria;
    const next = [
      ...criteria,
      { id: `c-${Date.now()}`, text, checked: false },
    ];
    setCriteria(next);
    setNewCriterion('');
    const ok = await handleSaveSpec(next);
    if (!ok) {
      setCriteria(prev);
      setNewCriterion(text);
    }
  };

  const handleRemoveCriterion = async (id: string) => {
    if (busy) return;
    const prev = criteria;
    const next = criteria.filter((c) => c.id !== id);
    setCriteria(next);
    const ok = await handleSaveSpec(next);
    if (!ok) {
      setCriteria(prev);
    }
  };

  const handleSendClarify = async () => {
    const content = chatInput.trim();
    if (!content) return;
    const matchedIds = Array.from(content.matchAll(/@\[fact:(\d+)\]/g))
      .map((m) => Number(m[1]))
      .filter((n) => Number.isFinite(n));
    await onClarify(content, matchedIds);
    setChatInput('');
  };

  const handleInsertFact = (factId: number) => {
    setChatInput((prev) =>
      `${prev}${prev && !prev.endsWith(' ') ? ' ' : ''}@[fact:${factId}] `,
    );
  };

  if (activeStep === 1) {
    return (
      <section className={styles.card}>
        <h2 className={styles.sectionTitle}>01 想法与上下文配置</h2>
        <div className={styles.subText} style={{ marginBottom: 14 }}>
          可先建草稿，无需在建单瞬间绑定代码仓；在右侧勾选本项目共享（PROJECT）事实后即可进入澄清与方案生成。
        </div>

        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              事项标题
            </div>
            <Input
              value={title}
              disabled={!canEdit || busy}
              maxLength={200}
              onChange={(e) => setTitle(e.target.value)}
            />
          </div>

          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              背景与目标说明
            </div>
            <Input.TextArea
              rows={3}
              value={description}
              disabled={!canEdit || busy}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="补充业务背景、目标或待解决问题"
            />
          </div>

          <div className={styles.twoCol}>
            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                交付模板
              </div>
              <Select
                style={{ width: '100%' }}
                value={templateCode}
                disabled={!canEdit || busy}
                options={TEMPLATE_OPTIONS}
                onChange={setTemplateCode}
              />
            </div>

            <div>
              <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
                目标代码仓（可选）
              </div>
              <Select
                allowClear
                style={{ width: '100%' }}
                value={repoId}
                disabled={!canEdit || busy}
                placeholder="非代码交付或草稿阶段可留空"
                options={detail.repos.map((r) => ({
                  value: r.id,
                  label: `${r.name}${r.enabled ? '' : '（未启用）'}`,
                }))}
                onChange={(val) => setRepoId(val)}
              />
            </div>
          </div>

          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              指定拍板审批人（可选，留空则由项目管理者或有写权限成员拍板）
            </div>
            <Select
              allowClear
              style={{ width: '100%' }}
              value={approverUserId}
              disabled={!canEdit || busy}
              placeholder="选择项目成员作为拍板人"
              options={detail.members.map((m) => ({
                value: m.userId,
                label: m.realName || m.username || `用户#${m.userId}`,
              }))}
              onChange={(val) => setApproverUserId(val)}
            />
          </div>

          {canEdit && (
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <Button type="primary" loading={busy} onClick={handleSaveBasic}>
                保存基础配置
              </Button>
            </div>
          )}
        </Space>
      </section>
    );
  }

  return (
    <div className={styles.twoCol}>
      <section className={styles.card}>
        <h2 className={styles.sectionTitle}>02 对话澄清</h2>
        <div className={styles.chatList}>
          {detail.clarifyMessages.length === 0 ? (
            <div className={styles.emptyHint}>
              暂无澄清对话，可引用项目共享事实补充边界与疑问。
            </div>
          ) : (
            detail.clarifyMessages.map((msg) => (
              <div
                key={msg.id}
                className={`${styles.chatBubble} ${
                  msg.role === 'USER' ? styles.chatBubbleUser : ''
                }`}
              >
                <div
                  style={{
                    fontSize: 12,
                    color: 'var(--sw-text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  {msg.actorName} · {msg.createdAt?.slice(0, 19).replace('T', ' ')}
                </div>
                <div>{msg.content}</div>
              </div>
            ))
          )}
        </div>

        {detail.shareableFacts.length > 0 && canEdit && (
          <div
            style={{
              display: 'flex',
              gap: 6,
              flexWrap: 'wrap',
              marginBottom: 8,
            }}
          >
            {detail.shareableFacts.slice(0, 6).map((f) => (
              <Button
                key={f.id}
                size="small"
                onClick={() => handleInsertFact(f.id)}
              >
                + @[fact:{f.id}]
              </Button>
            ))}
          </div>
        )}

        <Space.Compact style={{ width: '100%' }}>
          <Input
            value={chatInput}
            disabled={!canEdit || busy}
            placeholder="输入澄清说明或问题，支持 @[fact:id] 锚点"
            onChange={(e) => setChatInput(e.target.value)}
            onPressEnter={handleSendClarify}
          />
          <Button
            type="primary"
            icon={<SendOutlined />}
            loading={busy}
            disabled={!canEdit || !chatInput.trim()}
            onClick={handleSendClarify}
          >
            发送
          </Button>
        </Space.Compact>
      </section>

      <section className={styles.card}>
        <div className={styles.headerRow} style={{ marginBottom: 10 }}>
          <h2 className={styles.sectionTitle} style={{ margin: 0 }}>
            结构化需求规格（Spec）
          </h2>
          <span className={styles.subText} style={{ margin: 0 }}>
            {detail.spec.frozen ? '已冻结' : '编辑中'}
          </span>
        </div>

        <Space direction="vertical" size={10} style={{ width: '100%' }}>
          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              核心目标
            </div>
            <Input.TextArea
              rows={2}
              value={goal}
              disabled={!canEdit || detail.spec.frozen || busy}
              onChange={(e) => setGoal(e.target.value)}
            />
          </div>

          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              纳入范围（每行一条）
            </div>
            <Input.TextArea
              rows={2}
              value={inScopeText}
              disabled={!canEdit || detail.spec.frozen || busy}
              onChange={(e) => setInScopeText(e.target.value)}
            />
          </div>

          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 4 }}>
              不纳入范围（每行一条）
            </div>
            <Input.TextArea
              rows={2}
              value={outScopeText}
              disabled={!canEdit || detail.spec.frozen || busy}
              onChange={(e) => setOutScopeText(e.target.value)}
            />
          </div>

          <div>
            <div className={styles.kpiLabel} style={{ marginBottom: 6 }}>
              验收标准 Checklist（{criteria.length} 条）
            </div>
            {criteria.map((c) => (
              <div
                key={c.id}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  padding: '6px 10px',
                  marginBottom: 6,
                  borderRadius: 8,
                  background: 'var(--sw-surface-subtle)',
                  fontSize: 13,
                }}
              >
                <span>{c.text}</span>
                {canEdit && !detail.spec.frozen && (
                  <Button
                    type="text"
                    size="small"
                    disabled={busy}
                    icon={<DeleteOutlined />}
                    onClick={() => handleRemoveCriterion(c.id)}
                  />
                )}
              </div>
            ))}
            {canEdit && !detail.spec.frozen && (
              <Space.Compact style={{ width: '100%' }}>
                <Input
                  value={newCriterion}
                  disabled={busy}
                  placeholder="新增一条可逐项核对的验收标准"
                  onChange={(e) => setNewCriterion(e.target.value)}
                  onPressEnter={handleAddCriterion}
                />
                <Button
                  icon={<PlusOutlined />}
                  disabled={busy}
                  onClick={handleAddCriterion}
                >
                  添加
                </Button>
              </Space.Compact>
            )}
          </div>

          {canEdit && (
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                gap: 8,
                marginTop: 6,
                flexWrap: 'wrap',
              }}
            >
              {!detail.spec.frozen && (
                <Button loading={busy} onClick={() => handleSaveSpec()}>
                  保存规格
                </Button>
              )}
              <Button
                type="primary"
                loading={busy}
                onClick={onGeneratePlan}
              >
                冻结规格并生成方案
              </Button>
            </div>
          )}
        </Space>
      </section>
    </div>
  );
};

export default DeliveryEarlyStages;
