import {
  DownloadOutlined,
  EyeOutlined,
  PlusOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { history, useModel } from '@umijs/max';
import type { MenuProps, TableProps } from 'antd';
import {
  Alert,
  Button,
  Card,
  Dropdown,
  Empty,
  Form,
  Input,
  Modal,
  message,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd';
import { useCallback, useEffect, useState } from 'react';
import {
  type Quotation,
  type QuotationListVO,
  superworkApi,
} from '@/services/superwork/api';
import QuotationGenerateWizard from './GenerateWizard';
import './style.less';

const statuses = [
  'DRAFT',
  'INTERNAL_REVIEW',
  'APPROVED',
  'SENT',
  'ACCEPTED',
  'REJECTED',
  'EXPIRED',
];
const statusLabel: Record<string, string> = {
  DRAFT: '草稿',
  INTERNAL_REVIEW: '内部审核',
  APPROVED: '已批准',
  SENT: '已发送',
  ACCEPTED: '已接受',
  REJECTED: '已拒绝',
  EXPIRED: '已过期',
};
const statusColor: Record<string, string> = {
  DRAFT: 'default',
  INTERNAL_REVIEW: 'warning',
  APPROVED: 'processing',
  SENT: 'blue',
  ACCEPTED: 'success',
  REJECTED: 'error',
  EXPIRED: 'default',
};
const nextStatuses: Record<string, string[]> = {
  DRAFT: ['INTERNAL_REVIEW'],
  INTERNAL_REVIEW: ['APPROVED'],
  APPROVED: ['SENT'],
  SENT: ['ACCEPTED', 'REJECTED'],
};
const statusActionLabel: Record<string, string> = {
  INTERNAL_REVIEW: '提交审核',
  APPROVED: '批准',
  SENT: '标记已发送',
  ACCEPTED: '标记已接受',
  REJECTED: '标记已拒绝',
};
const money = (value?: number) =>
  value == null
    ? '—'
    : `¥ ${Number(value).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

export default function QuotationsPage() {
  const { initialState } = useModel('@@initialState');
  const canManage = [
    'admin',
    '系统管理员',
    'DIRECTOR',
    'DEPUTY_DIRECTOR',
    'BUSINESS_OWNER',
    'EFFECTIVENESS_OWNER',
    'BU_ADMIN',
  ].includes(initialState?.currentUser?.role || '');
  const [filterForm] = Form.useForm<{
    keyword?: string;
    status?: string;
    customerName?: string;
  }>();
  const [rows, setRows] = useState<QuotationListVO[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [wizardOpen, setWizardOpen] = useState(false);

  const load = useCallback(
    async (values = filterForm.getFieldsValue()) => {
      setLoading(true);
      setError('');
      try {
        const result = await superworkApi.getQuotations(values);
        setRows(Array.isArray(result) ? result : result?.records || []);
      } catch (e) {
        setRows([]);
        setError(e instanceof Error ? e.message : '报价单加载失败');
      } finally {
        setLoading(false);
      }
    },
    [filterForm],
  );
  useEffect(() => {
    void load();
  }, [load]);

  const exportQuotation = async (
    row: Pick<Quotation, 'id' | 'quotationNo'>,
  ) => {
    try {
      const blob = await superworkApi.exportQuotation(row.id);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = `报价单_${row.quotationNo}.xlsx`;
      anchor.click();
      URL.revokeObjectURL(url);
      message.success('导出成功');
    } catch (e) {
      message.error(e instanceof Error ? e.message : '导出失败');
    }
  };
  const updateStatus = (row: QuotationListVO, status: string) => {
    Modal.confirm({
      title: '确认变更报价单状态？',
      content: `将「${row.quotationNo}」变更为「${statusLabel[status]}」。`,
      okText: '确认',
      cancelText: '取消',
      onOk: async () => {
        await superworkApi.updateQuotationStatus(row.id, status);
        message.success('状态已更新');
        await load();
      },
    });
  };
  const remove = (row: QuotationListVO) => {
    Modal.confirm({
      title: '删除报价单',
      content: `确定删除「${row.quotationNo}」吗？此操作不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        await superworkApi.deleteQuotation(row.id);
        message.success('报价单已删除');
        await load();
      },
    });
  };

  const quotationActionItems = (row: QuotationListVO): MenuProps['items'] => [
    ...(canManage
      ? (nextStatuses[row.status] || []).map((status) => ({
          key: `status:${status}`,
          label: statusActionLabel[status] || statusLabel[status],
        }))
      : []),
    ...(canManage && row.status === 'DRAFT'
      ? [
          { type: 'divider' as const },
          { key: 'remove', label: '删除', danger: true },
        ]
      : []),
  ];
  const handleQuotationAction = (row: QuotationListVO, key: string) => {
    if (key === 'remove') {
      remove(row);
      return;
    }
    if (key.startsWith('status:'))
      updateStatus(row, key.slice('status:'.length));
  };


  const columns: TableProps<QuotationListVO>['columns'] = [
    {
      title: '报价单号',
      dataIndex: 'quotationNo',
      width: 180,
      render: (value, row) => (
        <Typography.Link
          strong
          onClick={() => history.push(`/quotations/${row.id}`)}
        >
          {value}
        </Typography.Link>
      ),
    },
    {
      title: '客户名称',
      dataIndex: 'customerName',
      width: 180,
      render: (value) => value || '—',
    },
    {
      title: '首年含税总价',
      dataIndex: 'firstYearTotalInclTax',
      width: 150,
      render: (value) => (
        <Typography.Text strong>{money(value)}</Typography.Text>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 110,
      render: (value) => (
        <Tag color={statusColor[value]}>{statusLabel[value] || value}</Tag>
      ),
    },
    {
      title: '关联商机',
      dataIndex: 'opportunityName',
      width: 200,
      render: (value, row) =>
          value ? (
            <Typography.Link onClick={() => history.push('/opportunities')}>
              {value}
              {row.variantName ? (
                <Typography.Text type="secondary"> · {row.variantName}</Typography.Text>
              ) : null}
              {row.isPreferred === 1 ? <Tag color="gold">首选</Tag> : null}
          </Typography.Link>
        ) : (
          '—'
        ),
    },
    {
      title: '版本',
      dataIndex: 'versionNo',
      width: 80,
      render: (value) => `V${value || 1}`,
    },
    {
      title: '报价日期',
      dataIndex: 'quoteDate',
      width: 120,
      render: (value) => value?.slice(0, 10) || '—',
    },
    {
      title: '到期',
      dataIndex: 'expireAt',
      width: 120,
      render: (value, row) => (
        <Typography.Text type={row.dueSoon ? 'danger' : undefined}>
          {value?.slice(0, 10) || '—'}
        </Typography.Text>
      ),
    },
    {
      title: '操作',
      key: 'action',
      width: 250,
      render: (_: unknown, row) => {
        const items = quotationActionItems(row) ?? [];
        return (
          <Space size={0}>
            <Button
              type="link"
              icon={<EyeOutlined />}
              onClick={() => history.push(`/quotations/${row.id}`)}
            >
              详情
            </Button>
            <Button
              type="link"
              icon={<DownloadOutlined />}
              onClick={() => void exportQuotation(row)}
            >
              导出
            </Button>
            {items.length > 0 && (
              <Dropdown
                trigger={['click']}
                menu={{
                  items,
                  onClick: ({ key }) => handleQuotationAction(row, key),
                }}
              >
                <Button type="link">操作</Button>
              </Dropdown>
            )}
          </Space>
        );
      },
    },
  ];
  return (
    <div className="sw-page sw-quotations">
      <div className="sw-page-header">
        <div>
          <Typography.Text className="sw-eyebrow">
            SALES / QUOTATIONS
          </Typography.Text>
          <Typography.Title level={2}>报价单管理</Typography.Title>
          <Typography.Paragraph type="secondary">
            从已发布报价策略生成报价单，跟踪审核、发送与成交状态。
          </Typography.Paragraph>
        </div>
        <Space>
          <Button icon={<ReloadOutlined />} onClick={() => void load()}>
            刷新
          </Button>
          {canManage && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => setWizardOpen(true)}
            >
              新建报价单
            </Button>
          )}
        </Space>
      </div>
      <Card variant="borderless" className="sw-filter-card">
        <Form form={filterForm} layout="inline" onFinish={() => void load()}>
          <Form.Item name="keyword" label="关键词">
            <Input allowClear placeholder="报价单号 / 客户名称" />
          </Form.Item>
          <Form.Item name="customerName" label="客户">
            <Input allowClear placeholder="客户名称" />
          </Form.Item>
          <Form.Item name="status" label="状态">
            <Select
              allowClear
              placeholder="全部状态"
              style={{ width: 140 }}
              options={statuses.map((status) => ({
                label: statusLabel[status],
                value: status,
              }))}
            />
          </Form.Item>
          <Space>
            <Button type="primary" htmlType="submit">
              查询
            </Button>
            <Button
              onClick={() => {
                filterForm.resetFields();
                void load({});
              }}
            >
              重置
            </Button>
          </Space>
        </Form>
      </Card>
      {error && (
        <Alert
          type="error"
          showIcon
          message="无法读取报价单"
          description={error}
          action={
            <Button size="small" onClick={() => void load()}>
              重试
            </Button>
          }
        />
      )}
      <Card variant="borderless" className="sw-table-card">
        <Table
          rowKey="id"
          loading={loading}
          columns={columns}
          dataSource={rows}
          pagination={false}
          scroll={{ x: 1180 }}
          locale={{ emptyText: <Empty description="暂无报价单" /> }}
        />
      </Card>
      <QuotationGenerateWizard
        open={wizardOpen}
        onClose={() => setWizardOpen(false)}
        onGenerated={() => void load()}
      />
    </div>
  );
}
