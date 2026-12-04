import { DeleteOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Col,
  Form,
  Input,
  InputNumber,
  Modal,
  message,
  Popconfirm,
  Row,
  Space,
  Switch,
  Tag,
  Typography,
} from 'antd';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { WORKFLOW_ROLE_OPTIONS } from '@/constants/roles';
import { superworkApi, type WorkflowConfig } from '@/services/superwork/api';
import '../workbench/style.less';
import './style.less';

const CANVAS_WIDTH = 1280;
const CANVAS_HEIGHT = 680;
const NODE_WIDTH = 200;
const NODE_HEIGHT = 96;
const LAYOUT_STORAGE_KEY = 'workflow-canvas-layouts-v1';

type WorkflowForm = {
  requirementType: string;
  fromStatus: string;
  toStatus: string;
  conditionType: string;
  allowedRoles: string[];
  isActive: number;
  sortOrder: number;
};
type Position = { x: number; y: number };
type NormalizedWorkflow = WorkflowConfig & {
  fromStatus: string;
  toStatus: string;
  allowedRoles: string[];
};
type Layouts = Record<string, Record<string, Position>>;
type GestureStart = { pointerId: number; source: HTMLElement; workflowType: string };
type DragState = GestureStart & { kind: 'drag'; status: string; offset: Position; original: Position };
type ConnectionState = {
  fromStatus: string;
  startX: number;
  startY: number;
  currentX: number;
  currentY: number;
};

type Gesture = DragState | (GestureStart & { kind: 'connect'; line: ConnectionState });
type DragPreview = { workflowType: string; status: string; position: Position };

function dragPosition(drag: DragState, point: Position): Position {
  return {
    x: Math.max(24, Math.min(point.x - drag.offset.x, CANVAS_WIDTH - NODE_WIDTH - 24)),
    y: Math.max(24, Math.min(point.y - drag.offset.y, CANVAS_HEIGHT - NODE_HEIGHT - 24)),
  };
}

function releasePointer(gesture: Gesture) {
  if (gesture.source.hasPointerCapture?.(gesture.pointerId)) {
    try {
      gesture.source.releasePointerCapture(gesture.pointerId);
    } catch {
      // 浏览器可能已在抬起指针时解除捕获。
    }
  }
}

const normalizeAllowedRoles = (
  value: WorkflowConfig['allowedRoles'],
): string[] => {
  if (Array.isArray(value)) return value;
  if (typeof value !== 'string') return [];
  try {
    const parsed = JSON.parse(value);
    return Array.isArray(parsed) ? parsed.map(String) : [];
  } catch {
    return [];
  }
};
const normalize = (item: WorkflowConfig): NormalizedWorkflow => ({
  ...item,
  fromStatus: item.fromStatus || item.currentStatus || '',
  toStatus: item.toStatus || item.nextStatus || '',
  allowedRoles: normalizeAllowedRoles(item.allowedRoles),
});
const defaultPosition = (index: number): Position => ({
  x: 80 + (index % 4) * 280,
  y: 80 + Math.floor(index / 4) * 180,
});

export default function SystemWorkflowPage() {
  const [form] = Form.useForm<WorkflowForm>();
  const canvasRef = useRef<HTMLDivElement>(null);
  const [configs, setConfigs] = useState<NormalizedWorkflow[]>([]);
  const [statusOptions, setStatusOptions] = useState<Record<string, string[]>>(
    {},
  );
  const [type, setType] = useState('');
  const [layouts, setLayouts] = useState<Layouts>({});
  const savedLayouts = useRef<Layouts>({});
  const activeType = useRef(type);
  activeType.current = type;
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<NormalizedWorkflow>();
  const [saving, setSaving] = useState(false);
  const gesture = useRef<Gesture | undefined>(undefined);
  const frame = useRef<number | undefined>(undefined);
  const lastPointer = useRef<Position | undefined>(undefined);
  const openConnection = useRef<((fromStatus: string, toStatus: string) => void) | undefined>(undefined);
  const [preview, setPreview] = useState<DragPreview>();
  const [connection, setConnection] = useState<ConnectionState>();

  const load = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      const [rows, options] = await Promise.all([
        superworkApi.getWorkflowConfigs(),
        superworkApi.getWorkflowStatusOptions(),
      ]);
      const normalized = (rows || []).map(normalize);
      const nextOptions = options || {};
      setConfigs(normalized);
      setStatusOptions(nextOptions);
      setType((current) =>
        current && nextOptions[current]
          ? current
          : Object.keys(nextOptions)[0] || normalized[0]?.requirementType || '',
      );
    } catch (e) {
      setError(e instanceof Error ? e.message : '工作流配置加载失败');
    } finally {
      setLoading(false);
    }
  }, []);
  useEffect(() => {
    try {
      const saved = localStorage.getItem(LAYOUT_STORAGE_KEY);
      if (saved) {
        const parsed: unknown = JSON.parse(saved);
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
          savedLayouts.current = parsed as Layouts;
          setLayouts(savedLayouts.current);
        }
      }
    } catch {
      savedLayouts.current = {};
    }
    void load();
  }, [load]);

  const statuses = useMemo(
    () => statusOptions[type] || [],
    [statusOptions, type],
  );
  const transitions = useMemo(
    () =>
      configs
        .filter((config) => config.requirementType === type)
        .sort((a, b) => (a.sortOrder || 0) - (b.sortOrder || 0)),
    [configs, type],
  );
  const activeLayout = useMemo(() => {
    const saved = layouts[type] || {};
    return Object.fromEntries(
      statuses.map((status, index) => [
        status,
        preview?.workflowType === type && preview.status === status
          ? preview.position : saved[status] || defaultPosition(index),
      ]),
    ) as Record<string, Position>;
  }, [layouts, preview, statuses, type]);
  const edges = useMemo(
    () =>
      transitions.flatMap((transition) => {
        const from = activeLayout[transition.fromStatus];
        const to = activeLayout[transition.toStatus];
        return from && to
          ? [
              {
                transition,
                startX: from.x + NODE_WIDTH,
                startY: from.y + NODE_HEIGHT / 2,
                endX: to.x,
                endY: to.y + NODE_HEIGHT / 2,
              },
            ]
          : [];
      }),
    [activeLayout, transitions],
  );
  const getCanvasPoint = useCallback((client: Position) => {
    const rect = canvasRef.current?.getBoundingClientRect();
    return rect ? { x: client.x - rect.left, y: client.y - rect.top } : client;
  }, []);
  const cancelGesture = useCallback(() => {
    const current = gesture.current;
    gesture.current = undefined;
    if (frame.current !== undefined) {
      window.cancelAnimationFrame(frame.current);
      frame.current = undefined;
    }
    lastPointer.current = undefined;
    if (current) releasePointer(current);
    setPreview(undefined);
    setConnection(undefined);
  }, []);
  useEffect(() => {
    const move = (event: PointerEvent) => {
      const current = gesture.current;
      if (!current || current.pointerId !== event.pointerId) return;
      lastPointer.current = { x: event.clientX, y: event.clientY };
      if (frame.current !== undefined) return;
      frame.current = window.requestAnimationFrame(() => {
        frame.current = undefined;
        const client = lastPointer.current;
        if (!client || gesture.current !== current || activeType.current !== current.workflowType) return;
        const point = getCanvasPoint(client);
        if (current.kind === 'drag') {
          setPreview({
            workflowType: current.workflowType, status: current.status,
            position: dragPosition(current, point),
          });
        } else {
          setConnection({ ...current.line, currentX: point.x, currentY: point.y });
        }
      });
    };
    const finish = (event: PointerEvent) => {
      const current = gesture.current;
      if (!current || current.pointerId !== event.pointerId) return;
      cancelGesture();
      if (activeType.current !== current.workflowType) return;
      if (current.kind === 'connect') {
        // 触屏会隐式捕获指针，用实际落点查目标，而非捕获后的事件来源。
        const hit = typeof document.elementFromPoint === 'function'
          ? document.elementFromPoint(event.clientX, event.clientY) : event.target;
        const node = hit instanceof Element ? hit.closest<HTMLElement>('[data-workflow-status]') : null;
        const to = node?.dataset.workflowStatus;
        if (to && to !== current.line.fromStatus && canvasRef.current?.contains(node)) {
          openConnection.current?.(current.line.fromStatus, to);
        }
        return;
      }
      const release = getCanvasPoint({ x: event.clientX, y: event.clientY });
      if (release.x === current.original.x + current.offset.x
          && release.y === current.original.y + current.offset.y) return;
      const point = dragPosition(current, release);
      if (point.x === current.original.x && point.y === current.original.y) return;
      const layout = savedLayouts.current;
      const next = {
        ...layout, [current.workflowType]: { ...layout[current.workflowType], [current.status]: point },
      };
      savedLayouts.current = next;
      setLayouts(next);
      try {
        localStorage.setItem(LAYOUT_STORAGE_KEY, JSON.stringify(next));
      } catch {
        message.warning('浏览器暂时无法保存布局，本次调整仅当前页面可见。');
      }
    };
    const cancelPointer = (event: PointerEvent) => {
      if (gesture.current?.pointerId === event.pointerId) cancelGesture();
    };
    const cancelOnEscape = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && gesture.current) {
        event.preventDefault();
        cancelGesture();
      }
    };
    window.addEventListener('pointermove', move);
    window.addEventListener('pointerup', finish);
    window.addEventListener('pointercancel', cancelPointer);
    window.addEventListener('lostpointercapture', cancelPointer);
    window.addEventListener('blur', cancelGesture);
    window.addEventListener('keydown', cancelOnEscape);
    return () => {
      if (frame.current !== undefined) window.cancelAnimationFrame(frame.current);
      const current = gesture.current;
      gesture.current = undefined;
      frame.current = undefined;
      if (current) releasePointer(current);
      window.removeEventListener('pointermove', move);
      window.removeEventListener('pointerup', finish);
      window.removeEventListener('pointercancel', cancelPointer);
      window.removeEventListener('lostpointercapture', cancelPointer);
      window.removeEventListener('blur', cancelGesture);
      window.removeEventListener('keydown', cancelOnEscape);
    };
  }, [cancelGesture, getCanvasPoint]);

  useEffect(() => {
    if (gesture.current && gesture.current.workflowType !== type) cancelGesture();
  }, [cancelGesture, type]);

  const openCreate = (fromStatus: string, toStatus: string) => {
    setEditing(undefined);
    form.setFieldsValue({
      requirementType: type,
      fromStatus,
      toStatus,
      conditionType: '',
      allowedRoles: ['解决方案经理'],
      isActive: 1,
      sortOrder: transitions.length + 1,
    });
    setOpen(true);
  };
  const openEdit = (config: NormalizedWorkflow) => {
    setEditing(config);
    form.setFieldsValue({
      requirementType: config.requirementType,
      fromStatus: config.fromStatus,
      toStatus: config.toStatus,
      conditionType: config.conditionType || config.transitionName || '',
      allowedRoles: config.allowedRoles,
      isActive: config.isActive ?? 1,
      sortOrder: config.sortOrder || 0,
    });
    setOpen(true);
  };
  openConnection.current = openCreate;

  const capture = (event: React.PointerEvent<HTMLElement>, next: Gesture) => {
    gesture.current = next;
    try {
      next.source.setPointerCapture?.(event.pointerId);
    } catch {
      // 全局事件仍可接住指针移动和结束。
    }
  };
  const startNodeDrag = (event: React.PointerEvent<HTMLElement>, status: string) => {
    if (gesture.current || event.button !== 0) return;
    const current = activeLayout[status];
    if (!current) return;
    event.preventDefault();
    const point = getCanvasPoint({ x: event.clientX, y: event.clientY });
    capture(event, {
      kind: 'drag', pointerId: event.pointerId, source: event.currentTarget,
      workflowType: type, status, original: current,
      offset: { x: point.x - current.x, y: point.y - current.y },
    });
  };
  const startConnection = (event: React.PointerEvent<HTMLElement>, status: string) => {
    event.stopPropagation();
    if (gesture.current || event.button !== 0) return;
    const position = activeLayout[status];
    if (!position) return;
    const x = position.x + NODE_WIDTH;
    const y = position.y + NODE_HEIGHT / 2;
    const line = { fromStatus: status, startX: x, startY: y, currentX: x, currentY: y };
    capture(event, {
      kind: 'connect', pointerId: event.pointerId, source: event.currentTarget, workflowType: type, line,
    });
    setConnection(line);
  };
  const save = async () => {
    const values = await form.validateFields();
    setSaving(true);
    try {
      const payload = { ...values, isActive: values.isActive ? 1 : 0 };
      if (editing) await superworkApi.updateWorkflowConfig(editing.id, payload);
      else await superworkApi.createWorkflowConfig(payload);
      message.success(editing ? '流转规则已更新' : '流转规则已创建');
      setOpen(false);
      await load();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '工作流规则保存失败');
    } finally {
      setSaving(false);
    }
  };
  const remove = async () => {
    if (!editing) return;
    try {
      await superworkApi.deleteWorkflowConfig(editing.id);
      message.success('流转规则已删除');
      setOpen(false);
      await load();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '工作流规则删除失败');
    }
  };

  return (
    <div className="sw-page sw-system-workflow">
      <div className="sw-page-header">
        <div>
          <Typography.Text className="sw-eyebrow">
            SYSTEM / WORKFLOW
          </Typography.Text>
          <Typography.Title level={2}>工作流配置</Typography.Title>
          <Typography.Paragraph type="secondary">
            拖拽状态节点调整布局，从节点右侧圆点拖到目标状态即可创建流转规则。
          </Typography.Paragraph>
        </div>
        <Button icon={<ReloadOutlined />} onClick={() => void load()}>
          刷新
        </Button>
      </div>
      {error && (
        <Alert
          type="error"
          showIcon
          message="无法读取工作流配置"
          description={error}
          action={
            <Button size="small" onClick={() => void load()}>
              重试
            </Button>
          }
        />
      )}
      <Space wrap className="sw-workflow-types">
        {Object.keys(statusOptions).map((key) => (
          <Button
            key={key}
            type={key === type ? 'primary' : 'default'}
            onClick={() => {
              if (key !== type) {
                cancelGesture();
                setType(key);
              }
            }}
          >
            {key}
          </Button>
        ))}
      </Space>
      <Card
        variant="borderless"
        loading={loading}
        className="sw-workflow-board"
      >
        {statuses.length ? (
          <div className="sw-workflow-canvas-shell">
            <div
              ref={canvasRef}
              className="sw-workflow-canvas"
              style={{ width: CANVAS_WIDTH, height: CANVAS_HEIGHT }}
            >
              <svg
                className="sw-workflow-lines"
                aria-hidden="true"
                viewBox={`0 0 ${CANVAS_WIDTH} ${CANVAS_HEIGHT}`}
              >
                {edges.map(({ transition, startX, startY, endX, endY }) => (
                  <path
                    key={transition.id}
                    d={`M ${startX} ${startY} L ${endX} ${endY}`}
                    className="sw-workflow-edge"
                  />
                ))}
                {connection && (
                  <path
                    d={`M ${connection.startX} ${connection.startY} L ${connection.currentX} ${connection.currentY}`}
                    className="sw-workflow-edge is-pending"
                  />
                )}
              </svg>
              {edges.map(({ transition, startX, startY, endX, endY }) => (
                <button
                  key={`badge-${transition.id}`}
                  type="button"
                  className="sw-workflow-edge-label"
                  style={{
                    left: (startX + endX) / 2 - 54,
                    top: (startY + endY) / 2 - 16,
                  }}
                  onClick={() => openEdit(transition)}
                >
                  {transition.conditionType ||
                    transition.transitionName ||
                    '手动流转'}
                </button>
              ))}
              {statuses.map((status) => {
                const position = activeLayout[status];
                const outgoing = transitions.filter(
                  (item) => item.fromStatus === status,
                ).length;
                const incoming = transitions.filter(
                  (item) => item.toStatus === status,
                ).length;
                return (
                  <article
                    key={status}
                    className="sw-workflow-node"
                    data-workflow-status={status}
                    style={{
                      transform: `translate(${position.x}px, ${position.y}px)`,
                    }}
                  >
                    <header
                      className="sw-workflow-node-head"
                      onPointerDown={(event) => startNodeDrag(event, status)}
                    >
                      <Typography.Text strong>{status}</Typography.Text>
                      <button
                        type="button"
                        className="sw-workflow-connect"
                        aria-label={`从${status}创建流转`}
                        onPointerDown={(event) =>
                          startConnection(event, status)
                        }
                      />
                    </header>
                    <div className="sw-workflow-node-body">
                      <Tag color="blue">流出 {outgoing}</Tag>
                      <Tag>流入 {incoming}</Tag>
                    </div>
                  </article>
                );
              })}
            </div>
          </div>
        ) : (
          <Typography.Text type="secondary">暂无状态节点</Typography.Text>
        )}
      </Card>
      <Modal
        title={editing ? '编辑流转规则' : '新增流转规则'}
        open={open}
        onCancel={() => setOpen(false)}
        onOk={() => void save()}
        okText="保存"
        cancelText="取消"
        confirmLoading={saving}
        destroyOnHidden
      >
        <Form form={form} layout="vertical">
          <Form.Item name="requirementType" label="需求类型">
            <Input disabled />
          </Form.Item>
          <Row gutter={14}>
            <Col span={12}>
              <Form.Item name="fromStatus" label="源状态">
                <Input disabled />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="toStatus" label="目标状态">
                <Input disabled />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item
            name="conditionType"
            label="流转说明"
            rules={[{ required: true, message: '请输入流转说明' }]}
          >
            <Input placeholder="例如：评估通过 / 进入设计阶段" />
          </Form.Item>
          <Form.Item
            name="allowedRoles"
            label="允许角色"
            rules={[{ required: true, message: '请选择至少一个角色' }]}
          >
            <Checkbox.Group options={WORKFLOW_ROLE_OPTIONS} />
          </Form.Item>
          <Row gutter={14}>
            <Col span={12}>
              <Form.Item
                name="isActive"
                label="启用状态"
                valuePropName="checked"
                getValueFromEvent={(value) => (value ? 1 : 0)}
              >
                <Switch checkedChildren="启用" unCheckedChildren="停用" />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="sortOrder" label="排序">
                <InputNumber min={0} style={{ width: '100%' }} />
              </Form.Item>
            </Col>
          </Row>
        </Form>
        {editing && (
          <Popconfirm
            title="删除这条流转规则吗？"
            okText="删除"
            cancelText="取消"
            okButtonProps={{ danger: true }}
            onConfirm={() => void remove()}
          >
            <Button danger icon={<DeleteOutlined />}>
              删除规则
            </Button>
          </Popconfirm>
        )}
      </Modal>
    </div>
  );
}
