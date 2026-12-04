import {
  ArrowLeftOutlined,
  CheckCircleOutlined,
  CopyOutlined,
  DownloadOutlined,
  PlusOutlined,
  SaveOutlined,
  SendOutlined,
  StarOutlined,
} from '@ant-design/icons';
import { history, useParams } from '@umijs/max';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Divider,
  Empty,
  Input,
  InputNumber,
  message,
  Modal,
  Row,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tag,
  Typography,
} from 'antd';
import type { TableProps } from 'antd';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  type Quotation,
  type QuotationLineItem,
  type QuotationLineItemOverride,
  type QuotationPricingResult,
  superworkApi,
} from '@/services/superwork/api';
import { returnFromBrief } from '@/utils/briefReturn';
import '../workbench/style.less';
import './style.less';

const money = (value?: number) =>
  value == null
    ? '—'
    : `¥ ${Number(value).toLocaleString('zh-CN', {
        minimumFractionDigits: 2,
        maximumFractionDigits: 2,
      })}`;
const pct = (value?: number) =>
  value == null ? '—' : `${(Number(value) * 100).toFixed(1)}%`;

type Draft = { rows: QuotationLineItem[]; removed: number[]; revision: number };

function overridesFor(draft: Draft): QuotationLineItemOverride[] {
  return [
    ...draft.rows.map((item) => ({
      lineItemId: item.id > 0 ? item.id : undefined,
      policyItemId: item.policyItemId,
      isSelected: item.isSelected === 1,
      quantity: item.quantity,
      discountRate: item.discountRate,
      unitPriceExTax: item.unitPriceExTax,
      costPriceExTax: item.costPriceExTax,
      isCustom: item.isCustom === 1,
      isFirstYearFree: item.isFirstYearFree === 1,
      priceOverrideReason: item.priceOverrideReason,
      section: item.section,
      itemName: item.itemName,
      description: item.description,
      sortOrder: item.sortOrder,
    })),
    ...draft.removed.map((lineItemId) => ({ lineItemId, remove: true })),
  ];
}

export default function QuotationEditor() {
  const { id } = useParams<{ id: string }>();
  return <QuotationWorkspace key={id} quotationId={Number(id)} />;
}

/** 明细是草稿，金额只采用当前草稿对应的服务端试算。 */
function QuotationWorkspace({ quotationId }: { quotationId: number }) {
  const [quotation, setQuotation] = useState<Quotation>();
  const [draft, setDraft] = useState<Draft>({ rows: [], removed: [], revision: 0 });
  const currentDraft = useRef(draft);
  const customId = useRef(0);
  const [pricedDraft, setPricedDraft] = useState<{ revision: number; result: QuotationPricingResult }>();
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const detailRequest = useRef(0);
  const previewRequest = useRef(0);
  const mounted = useRef(false);
  const savingRef = useRef(false);
  const { rows } = draft;
  const pricing = pricedDraft?.revision === draft.revision ? pricedDraft.result : undefined;
  const computedRows = useMemo(() => {
    const byId = new Map<number, QuotationLineItem>();
    const computedCustomRows: QuotationLineItem[] = [];
    for (const item of pricing?.lineItems ?? []) {
      if (item.id > 0) byId.set(item.id, item);
      else if (item.isCustom === 1) computedCustomRows.push(item);
    }
    // 后端按请求顺序追加尚未落库的自定义行，不能把无 ID 的计算行拿来替换草稿。
    let index = 0;
    for (const row of rows) {
      if (row.id < 0) {
        const item = computedCustomRows[index++];
        if (item) byId.set(row.id, item);
      }
    }
    return byId;
  }, [pricing, rows]);

  const load = useCallback(async () => {
    if (!mounted.current) return;
    const request = ++detailRequest.current;
    ++previewRequest.current;
    setLoading(true);
    setError('');
    try {
      if (!Number.isSafeInteger(quotationId) || quotationId <= 0) {
        setQuotation(undefined);
        setError('报价单编号无效');
        return;
      }
      const detail = await superworkApi.getQuotationDetail(quotationId);
      if (request !== detailRequest.current) return;
      if (detail.id !== quotationId) throw new Error('报价单与当前选择不一致');
      const next = { rows: detail.lineItems ?? [], removed: [], revision: currentDraft.current.revision + 1 };
      currentDraft.current = next;
      setDraft(next);
      setQuotation(detail);
      setPricedDraft({
        revision: next.revision,
        result: {
          lineItems: next.rows,
          firstYearTotalExTax: detail.firstYearTotalExTax,
          firstYearTotalInclTax: detail.firstYearTotalInclTax,
          subsequentYearTotalExTax: detail.subsequentYearTotalExTax,
          subsequentYearTotalInclTax: detail.subsequentYearTotalInclTax,
          grossMarginRate: detail.grossMarginRate,
          discountOverride: detail.discountOverride === 1,
          violations: [],
        },
      });
    } catch (e) {
      if (request === detailRequest.current) setError(e instanceof Error ? e.message : '报价单加载失败');
    } finally {
      if (request === detailRequest.current) setLoading(false);
    }
  }, [quotationId]);

  useEffect(() => {
    mounted.current = true;
    void load();
    return () => {
      mounted.current = false;
      ++detailRequest.current;
      ++previewRequest.current;
    };
  }, [load]);

  const editable = quotation?.status === 'DRAFT' || quotation?.status === 'INTERNAL_REVIEW';

  const preview = async () => {
    if (!quotation?.policyId || savingRef.current) return;
    const request = ++previewRequest.current;
    const snapshot = currentDraft.current;
    const isCurrent = () => request === previewRequest.current && snapshot === currentDraft.current;
    try {
      const result = await superworkApi.previewQuotation({
        quotationId,
        policyId: quotation.policyId,
        customerName: quotation.customerName || '',
        lineItemOverrides: overridesFor(snapshot),
      });
      if (isCurrent()) setPricedDraft({ revision: snapshot.revision, result });
    } catch (e) {
      if (isCurrent()) message.error(e instanceof Error ? e.message : '试算失败');
    }
  };

  const changeDraft = (
    update: (current: Draft) => Pick<Draft, 'rows' | 'removed'>,
  ) => {
    if (savingRef.current) return;
    const previous = currentDraft.current;
    const next = { ...update(previous), revision: previous.revision + 1 };
    currentDraft.current = next;
    setDraft(next);
  };
  const updateRow = (id: number, patch: Partial<QuotationLineItem>) => {
    changeDraft((current) => ({
      ...current, rows: current.rows.map((row) => row.id === id ? { ...row, ...patch } : row),
    }));
  };

  const addCustomRow = () => {
    changeDraft((current) => ({
      ...current,
      rows: [...current.rows, {
        id: --customId.current,
        quotationId,
        section: '定制开发',
        itemName: '自定义项',
        isSelected: 1,
        isCustom: 1,
        isFirstYearFree: 0,
        quantity: 1,
        discountRate: 1,
        unitPriceExTax: 0,
        taxRate: 0.06,
        sortOrder: current.rows.length,
      }],
    }));
  };

  const removeRow = (id: number) => {
    changeDraft((current) => ({
      rows: current.rows.filter((row) => row.id !== id),
      removed: id > 0 ? [...current.removed, id] : current.removed,
    }));
  };

  const save = async () => {
    if (!quotation || savingRef.current) return;
    savingRef.current = true;
    ++previewRequest.current;
    const snapshot = currentDraft.current;
    setSaving(true);
    try {
      await superworkApi.updateQuotation(quotationId, {
        customerName: quotation.customerName,
        contactPerson: quotation.contactPerson,
        contactPhone: quotation.contactPhone,
        contactEmail: quotation.contactEmail,
        deliveryPeriod: quotation.deliveryPeriod,
        quoteDate: quotation.quoteDate,
        validityDays: quotation.validityDays,
        quotationNote: quotation.quotationNote,
        lineItemOverrides: overridesFor(snapshot),
      });
      if (mounted.current) {
        message.success('报价单已保存');
        await load();
      }
    } catch (e) {
      if (mounted.current) message.error(e instanceof Error ? e.message : '保存失败');
    } finally {
      savingRef.current = false;
      if (mounted.current) setSaving(false);
    }
  };

  const transition = async (status: string) => {
    try {
      await superworkApi.updateQuotationStatus(quotationId, status);
      message.success('状态已更新');
      await load();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '状态更新失败');
    }
  };

  const createNewVersion = async () => {
    try {
      const created = await superworkApi.createQuotationVersion(quotationId);
      message.success(`已生成新版本 ${created.quotationNo}`);
      history.push(`/quotations/${created.id}`);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '生成版本失败');
    }
  };

  const setPreferred = async () => {
    try {
      await superworkApi.setQuotationPreferred(quotationId);
      message.success('已设为该商机的首选方案');
      await load();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '设置首选失败');
    }
  };

  const exportExcel = async () => {
    if (!quotation) return;
    try {
      const blob = await superworkApi.exportQuotation(quotationId);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = `报价单_${quotation.quotationNo}.xlsx`;
      anchor.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '导出失败');
    }
  };

  const requestDiscount = () => {
    let reason = '';
    Modal.confirm({
      title: '提交折扣审批',
      content: (
        <Input.TextArea
          rows={3}
          placeholder="请说明折扣原因，如竞品对标、客户预算限制"
          onChange={(e) => {
            reason = e.target.value;
          }}
        />
      ),
      onOk: async () => {
        await superworkApi.requestQuotationDiscount(quotationId, {
          requestedDiscount: pricing?.effectiveDiscount,
          reason,
        });
        message.success('折扣审批已提交');
        await load();
      },
    });
  };

  const columns: TableProps<QuotationLineItem>['columns'] = [
    {
      title: '启用',
      width: 60,
      render: (_, row) => (
        <Switch
          size="small"
          checked={row.isSelected === 1}
          disabled={!editable || saving}
          onChange={(checked) => updateRow(row.id, { isSelected: checked ? 1 : 0 })}
        />
      ),
    },
    {
      title: '分组 / 明细',
      render: (_, row) => (
        <div>
          <Typography.Text strong>
            {row.itemName}
            {row.isCustom === 1 && (
              <Tag color="purple" style={{ marginLeft: 6 }}>
                自定义
              </Tag>
            )}
          </Typography.Text>
          <Typography.Text type="secondary" className="sw-quotation-subtitle">
            {row.section}
            {row.description ? ` · ${row.description}` : ''}
          </Typography.Text>
        </div>
      ),
    },
    {
      title: '数量',
      width: 90,
      render: (_, row) => (
        <InputNumber
          min={0}
          step={1}
          aria-label={`${row.itemName}数量`}
          disabled={!editable || saving}
          value={row.quantity}
          onChange={(value) => updateRow(row.id, { quantity: Number(value || 0) })}
        />
      ),
    },
    {
      title: '未税单价',
      width: 130,
      render: (_, row) =>
        row.chargeMethod === 'PERCENT_OF_BASE' ? (
          <Typography.Text type="secondary">
            {pct(row.unitPriceExTax)} × {row.category || '基数'}
          </Typography.Text>
        ) : (
          <InputNumber
            min={0}
            disabled={!editable || saving}
            value={row.unitPriceExTax}
            onChange={(value) => updateRow(row.id, { unitPriceExTax: Number(value || 0) })}
          />
        ),
    },
    {
      title: '折扣',
      width: 90,
      render: (_, row) => (
        <InputNumber
          min={0}
          max={1}
          step={0.05}
          aria-label={`${row.itemName}折扣`}
          disabled={!editable || saving}
          value={row.discountRate}
          onChange={(value) => updateRow(row.id, { discountRate: Number(value ?? 1) })}
        />
      ),
    },
    {
      title: '首年免收费',
      width: 90,
      render: (_, row) => (
        <Switch
          size="small"
          checked={row.isFirstYearFree === 1}
          disabled={!editable || saving}
          onChange={(checked) => updateRow(row.id, { isFirstYearFree: checked ? 1 : 0 })}
        />
      ),
    },
    {
      title: '首年小计',
      width: 130,
      render: (_, row) => <Typography.Text>{money(computedRows.get(row.id)?.subtotalInclTax)}</Typography.Text>,
    },
    {
      title: '',
      width: 70,
      render: (_, row) =>
        editable && row.isCustom === 1 ? (
          <Button type="link" danger size="small" disabled={saving} onClick={() => removeRow(row.id)}>
            删除
          </Button>
        ) : null,
    },
  ];

  const violations = pricing?.violations || [];
  const margin = pricing?.grossMarginRate;

  if (loading) {
    return (
      <div className="sw-page sw-quotations">
        <Spin />
      </div>
    );
  }

  if (error || !quotation) {
    return (
      <div className="sw-page sw-quotations">
        <Alert type="error" showIcon title="无法打开报价单" description={error}
          action={<Button onClick={() => returnFromBrief('/quotations')}>返回</Button>} />
      </div>
    );
  }

  return (
    <div className="sw-page sw-quotations">
      <div className="sw-page-header">
        <div>
          <Typography.Text className="sw-eyebrow">SALES / QUOTATION EDITOR</Typography.Text>
          <Typography.Title level={2}>
            {quotation.quotationNo}
            {quotation.isPreferred === 1 && (
              <Tag color="gold" style={{ marginLeft: 8 }}>
                首选方案
              </Tag>
            )}
          </Typography.Title>
          <Typography.Paragraph type="secondary">
            {quotation.variantName || '默认方案'} · V{quotation.versionNo || 1} ·{' '}
            {quotation.opportunityName || '未关联商机'}
          </Typography.Paragraph>
        </div>
        <Space wrap>
          <Button icon={<ArrowLeftOutlined />} onClick={() => returnFromBrief('/quotations')}>
            返回
          </Button>
          {editable && (
            <Button aria-label="保存草稿" icon={<SaveOutlined />} loading={saving} onClick={() => void save()}>
              保存草稿
            </Button>
          )}
          <Button icon={<CopyOutlined />} onClick={() => void createNewVersion()}>
            生成新版本
          </Button>
          {quotation.opportunityId && quotation.isPreferred !== 1 && (
            <Button icon={<StarOutlined />} onClick={() => void setPreferred()}>
              设为首选
            </Button>
          )}
          <Button icon={<DownloadOutlined />} onClick={() => void exportExcel()}>
            导出 Excel
          </Button>
          {editable && quotation.status === 'DRAFT' && (
            <Button
              type="primary"
              icon={<SendOutlined />}
              onClick={() => void transition('INTERNAL_REVIEW')}
            >
              提交审核
            </Button>
          )}
          {quotation.status === 'INTERNAL_REVIEW' && (
            <>
              <Button type="primary" icon={<CheckCircleOutlined />} onClick={() => void transition('APPROVED')}>
                批准
              </Button>
              <Button onClick={() => void transition('DRAFT')}>退回</Button>
            </>
          )}
          {quotation.status === 'APPROVED' && (
            <Button type="primary" onClick={() => void transition('SENT')}>
              标记已发送
            </Button>
          )}
          {quotation.status === 'SENT' && (
            <>
              <Button type="primary" onClick={() => void transition('ACCEPTED')}>
                客户已接受
              </Button>
              <Button danger onClick={() => void transition('REJECTED')}>
                客户已拒绝
              </Button>
            </>
          )}
        </Space>
      </div>

      {violations.length > 0 && (
        <Alert
          type="warning"
          showIcon
          message="报价校验提示"
          description={
            <ul style={{ margin: 0, paddingLeft: 18 }}>
              {violations.map((v) => (
                <li key={v}>{v}</li>
              ))}
            </ul>
          }
          action={
            pricing?.discountOverride ? (
              <Button size="small" onClick={requestDiscount}>
                提交折扣审批
              </Button>
            ) : undefined
          }
        />
      )}

      <Row gutter={16}>
        <Col xs={24} xl={17}>
          <Card
            variant="borderless"
            title="报价明细"
            extra={
              editable && (
                <Space>
                  <Button size="small" disabled={saving} icon={<PlusOutlined />} onClick={addCustomRow}>
                    新增自定义行
                  </Button>
                  <Button size="small" disabled={saving} onClick={() => void preview()}>
                    重新试算
                  </Button>
                </Space>
              )
            }
          >
            <Table
              rowKey="id"
              size="small"
              columns={columns}
              dataSource={rows}
              pagination={false}
              scroll={{ x: 1050 }}
              locale={{ emptyText: <Empty description="暂无报价明细" /> }}
            />
          </Card>
        </Col>
        <Col xs={24} xl={7}>
          <Card variant="borderless" title="报价汇总">
            {!pricing && (
              <Typography.Paragraph type="secondary">明细已修改，请重新试算查看金额。</Typography.Paragraph>
            )}
            <Space direction="vertical" size={6} style={{ width: '100%' }}>
              <div>
                <Typography.Text type="secondary">首年未税</Typography.Text>
                <Typography.Title level={4}>
                  {money(pricing?.firstYearTotalExTax)}
                </Typography.Title>
              </div>
              <div>
                <Typography.Text type="secondary">首年含税</Typography.Text>
                <Typography.Title level={4}>
                  {money(pricing?.firstYearTotalInclTax)}
                </Typography.Title>
              </div>
              <div>
                <Typography.Text type="secondary">次年及以后（含税）</Typography.Text>
                <Typography.Title level={5}>
                  {money(pricing?.subsequentYearTotalInclTax)}
                </Typography.Title>
              </div>
              <div>
                <Typography.Text type="secondary">最低折扣 / 底价</Typography.Text>
                <div>
                  <Tag color={pricing?.discountOverride ? 'error' : 'default'}>
                    {pct(pricing?.effectiveDiscount)}
                  </Tag>
                  <Typography.Text type="secondary">
                    底价 {pct(pricing?.floorDiscount)}
                  </Typography.Text>
                </div>
              </div>
              <div>
                <Typography.Text type="secondary">首年毛利率</Typography.Text>
                <div>
                  <Tag color={(margin ?? 1) < 0.3 ? 'warning' : 'success'}>{pct(margin)}</Tag>
                </div>
              </div>
            </Space>
          </Card>
          <Divider />
          <Descriptions column={1} size="small" bordered>
            <Descriptions.Item label="客户">{quotation.customerName || '—'}</Descriptions.Item>
            <Descriptions.Item label="状态">
              <Tag>{quotation.status}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="报价日期">
              {quotation.quoteDate?.slice(0, 10) || '—'}
            </Descriptions.Item>
            <Descriptions.Item label="有效期">
              {quotation.validityDays || 30} 天
            </Descriptions.Item>
            <Descriptions.Item label="计税模式">
              {quotation.taxMode === 'TAX_INCLUDED' ? '含税' : '未税'}
            </Descriptions.Item>
          </Descriptions>
          {editable && (
            <Select
              style={{ width: '100%', marginTop: 12 }}
              placeholder="有效期"
              aria-label="有效期"
              value={String(quotation.validityDays || 30)}
              disabled={saving}
              onChange={(value) => {
                if (!savingRef.current) {
                  setQuotation((current) => current ? { ...current, validityDays: Number(value) } : current);
                }
              }}
              options={[15, 30, 45, 60, 90].map((d) => ({
                label: `${d} 天`,
                value: String(d),
              }))}
            />
          )}
        </Col>
      </Row>
    </div>
  );
}
