import {
  ReloadOutlined,
  SaveOutlined,
  SettingOutlined,
} from '@ant-design/icons';
import { useModel } from '@umijs/max';
import {
  Alert,
  Button,
  Card,
  Col,
  Empty,
  Form,
  Input,
  InputNumber,
  message,
  Row,
  Space,
  Spin,
  Switch,
  Tag,
  Typography,
} from 'antd';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ApiRequestError,
  type SystemConfigGroup,
  type SystemConfigGroupSummary,
  type SystemConfigItem,
  superworkApi,
} from '@/services/superwork/api';
import '../workbench/style.less';
import './style.less';

const canManageRole = (role?: string) =>
  [
    'admin',
    '系统管理员',
    'DIRECTOR',
    'DEPUTY_DIRECTOR',
    'BUSINESS_OWNER',
    'EFFECTIVENESS_OWNER',
    'BU_ADMIN',
  ].includes(role || '');

type ConfigDraft = Record<string, { value: string; revision: number }>;
type GroupSelection = { code: string };

const isReadDenied = (error: unknown) =>
  error instanceof ApiRequestError
    && [401, 403, 404].some((value) => value === error.code || value === error.status);

export default function SystemConfigsPage() {
  const { initialState } = useModel('@@initialState');
  const canManage = canManageRole(initialState?.currentUser?.role);
  const [groups, setGroups] = useState<SystemConfigGroupSummary[]>([]);
  const [group, setGroup] = useState<SystemConfigGroup>();
  const [selected, setSelected] = useState('');
  const [drafts, setDrafts] = useState<Record<string, ConfigDraft>>({});
  const revision = useRef(0);
  const activeGroup = useRef<GroupSelection | undefined>(undefined);
  const catalogRead = useRef(0);
  const groupRead = useRef(0);
  const confirmedWrite = useRef(0);
  const accessEpoch = useRef(0);
  const confirmedGroup = useRef<GroupSelection | undefined>(undefined);
  const activeSaves = useRef(new Set<string>());
  const [savingGroups, setSavingGroups] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [groupLoading, setGroupLoading] = useState(false);
  const [catalogError, setCatalogError] = useState('');
  const [catalogDenied, setCatalogDenied] = useState(false);
  const [groupError, setGroupError] = useState('');

  const selectGroup = useCallback((code: string) => {
    if (activeGroup.current?.code === code) return;
    activeGroup.current = code ? { code } : undefined;
    confirmedGroup.current = undefined;
    ++groupRead.current;
    setSelected(code);
    setGroup(undefined);
    setGroupError('');
  }, []);

  const revokeReadAccess = useCallback((code?: string) => {
    ++accessEpoch.current;
    ++groupRead.current;
    confirmedGroup.current = undefined;
    setGroup(undefined);
    setGroupLoading(false);
    if (code) {
      setDrafts((current) => {
        const next = { ...current };
        delete next[code];
        return next;
      });
    } else {
      setCatalogDenied(true);
      setGroups([]);
      setDrafts({});
      selectGroup('');
    }
  }, [selectGroup]);

  const loadGroup = useCallback(async (code: string) => {
    const selection = activeGroup.current;
    if (!selection || selection.code !== code) return;
    const request = ++groupRead.current;
    const writesAtRead = confirmedWrite.current;
    const isCurrent = () => activeGroup.current === selection && request === groupRead.current;
    setGroupLoading(true);
    setGroupError('');
    try {
      const next = await superworkApi.getSystemConfigGroup(code);
      if (!isCurrent() || writesAtRead !== confirmedWrite.current) return;
      if (next?.groupCode !== code || !Array.isArray(next.items)) throw new Error('配置详情与当前分组不一致');
      confirmedGroup.current = selection;
      setGroup(next);
    } catch (e) {
      if (!isCurrent()) return;
      const denied = isReadDenied(e);
      // 旧的成功 GET 不能覆盖 PUT 回执，但明确拒绝仍能撤下已经展示的配置。
      if (!denied && writesAtRead !== confirmedWrite.current) return;
      if (denied) revokeReadAccess(code);
      else confirmedGroup.current = undefined;
      setGroupError(e instanceof Error ? e.message : '配置组加载失败');
    } finally {
      if (isCurrent()) setGroupLoading(false);
    }
  }, [revokeReadAccess]);

  const loadGroups = useCallback(async () => {
    const request = ++catalogRead.current;
    setLoading(true);
    setCatalogError('');
    try {
      const result = await superworkApi.getSystemConfigGroups();
      if (request !== catalogRead.current) return;
      const next = result ?? [];
      setCatalogDenied(false);
      setGroups(next);
      if (!next.some((item) => item.groupCode === activeGroup.current?.code)) {
        selectGroup(next[0]?.groupCode ?? '');
      }
    } catch (e) {
      if (request === catalogRead.current) {
        if (isReadDenied(e)) revokeReadAccess();
        setCatalogError(e instanceof Error ? e.message : '配置列表加载失败');
      }
    } finally {
      if (request === catalogRead.current) setLoading(false);
    }
  }, [revokeReadAccess, selectGroup]);
  useEffect(() => {
    void loadGroups();
    return () => {
      ++catalogRead.current;
      ++groupRead.current;
    };
  }, [loadGroups]);
  useEffect(() => {
    if (selected) void loadGroup(selected);
  }, [selected, loadGroup]);

  const configuredCount = useMemo(
    () => group?.items.filter((item) => item.configured).length || 0,
    [group],
  );
  const currentDraft = drafts[selected] ?? {};
  const saving = savingGroups.includes(selected);
  const canSave = Boolean(canManage && group?.groupCode === selected && !groupError && !saving
    && confirmedGroup.current === activeGroup.current
    && group?.items.some((item) => currentDraft[item.key] !== undefined));
  const setValue = (key: string, value: string) => {
    if (!selected || group?.groupCode !== selected || activeGroup.current?.code !== selected || !canManage) return;
    const edit = { value, revision: ++revision.current };
    setDrafts((current) => ({ ...current, [selected]: { ...current[selected], [key]: edit } }));
  };

  const save = async () => {
    const selection = activeGroup.current;
    if (!canSave || !selection || confirmedGroup.current !== selection || group?.groupCode !== selection.code
        || activeSaves.current.has(selection.code)) return;
    const code = selection.code;
    const allowed = new Set(group.items.map((item) => item.key));
    const sent = Object.entries(currentDraft).filter(([key]) => allowed.has(key));
    if (!sent.length) return;
    activeSaves.current.add(code);
    setSavingGroups((current) => [...current, code]);
    const permissionAtSave = accessEpoch.current;
    try {
      const saved = await superworkApi.saveSystemConfigGroup(code,
        Object.fromEntries(sent.map(([key, edit]) => [key, edit.value])));
      if (permissionAtSave !== accessEpoch.current) return;
      if (saved?.groupCode !== code || !Array.isArray(saved.items)) {
        throw new Error('配置回执与提交的分组不一致');
      }
      setDrafts((current) => {
        const remaining = { ...current[code] };
        for (const [key, edit] of sent) {
          if (remaining[key]?.revision === edit.revision) delete remaining[key];
        }
        return { ...current, [code]: remaining };
      });
      if (activeGroup.current === selection && confirmedGroup.current === selection) {
        ++confirmedWrite.current;
        const sentKeys = new Set(sent.map(([key]) => key));
        const acknowledged = new Map(saved.items.filter((item) => sentKeys.has(item.key))
          .map((item) => [item.key, item]));
        setGroup((current) => current?.groupCode === code ? {
          ...current,
          items: current.items.map((item) => acknowledged.get(item.key) ?? item),
        } : current);
      } else if (activeGroup.current?.code === code) {
        void loadGroup(code);
      }
      void loadGroups();
      message.success('系统配置已保存');
    } catch (e) {
      message.error(e instanceof Error ? e.message : '系统配置保存失败');
    } finally {
      activeSaves.current.delete(code);
      setSavingGroups((current) => current.filter((item) => item !== code));
    }
  };
  const renderItem = (item: SystemConfigItem) => {
    const value = currentDraft[item.key]?.value ?? (item.sensitive ? '' : item.value || '');
    if (item.valueType === 'BOOLEAN')
      return (
        <Switch
          checked={value === 'true'}
          aria-label={item.name}
          disabled={!canManage}
          onChange={(checked) => setValue(item.key, String(checked))}
        />
      );
    if (item.valueType === 'NUMBER')
      return (
        <InputNumber
          value={value ? Number(value) : undefined}
          aria-label={item.name}
          disabled={!canManage}
          style={{ width: '100%' }}
          onChange={(next) =>
            setValue(item.key, next == null ? '' : String(next))
          }
        />
      );
    return (
      <Input
        value={value}
        aria-label={item.name}
        disabled={!canManage}
        type={
          item.sensitive || item.valueType === 'PASSWORD' ? 'password' : 'text'
        }
        autoComplete={item.sensitive ? 'new-password' : 'off'}
        placeholder={
          item.sensitive && item.configured
            ? '已配置；留空保持不变'
            : item.description || `请输入${item.name}`
        }
        onChange={(event) => setValue(item.key, event.target.value)}
      />
    );
  };
  const sortedItems = group
    ? [...group.items].sort((a, b) => a.sortOrder - b.sortOrder)
    : [];
  return (
    <div className="sw-page sw-system-configs">
      <div className="sw-page-header">
        <div>
          <Typography.Text className="sw-eyebrow">
            SYSTEM / CONFIGURATION
          </Typography.Text>
          <Typography.Title level={2}>配置管理</Typography.Title>
          <Typography.Paragraph type="secondary">
            统一维护系统集成、服务地址、功能开关与敏感凭据。敏感信息不会回显。
          </Typography.Paragraph>
        </div>
        <Space>
          <Button aria-label="刷新配置" icon={<ReloadOutlined />} onClick={() => {
            void loadGroups();
            if (selected) void loadGroup(selected);
          }}>
            刷新
          </Button>
          {canManage && !catalogDenied && (
            <Button
              type="primary"
              icon={<SaveOutlined />}
              loading={saving}
              disabled={!canSave}
              aria-label="保存配置"
              onClick={() => void save()}
            >
              保存配置
            </Button>
          )}
        </Space>
      </div>
      {catalogError && (
        <Alert
          type="error"
          showIcon
          title="配置分组列表读取失败"
          description={catalogError}
          action={
            <Button size="small" onClick={() => void loadGroups()}>
              重试
            </Button>
          }
        />
      )}
      <Spin spinning={loading}>
        <Row gutter={16} align="top">
          <Col xs={24} lg={7}>
            <Card variant="borderless" className="sw-config-group-card">
              <Typography.Text strong>配置分组</Typography.Text>
              <div className="sw-config-group-list">
                {groups.map((item) => (
                  <button
                    type="button"
                    key={item.groupCode}
                    className={selected === item.groupCode ? 'is-selected' : ''}
                    aria-pressed={selected === item.groupCode}
                    onClick={() => selectGroup(item.groupCode)}
                  >
                    <SettingOutlined />
                    <span>
                      <strong>{item.groupName}</strong>
                      <small>
                        {item.configuredCount}/{item.itemCount} 项已配置
                      </small>
                    </span>
                  </button>
                ))}
                {!groups.length && (
                  <Empty
                    image={Empty.PRESENTED_IMAGE_SIMPLE}
                    description="暂无配置组"
                  />
                )}
              </div>
            </Card>
          </Col>
          <Col xs={24} lg={17}>
            {groupError ? (
              <Alert type="error" showIcon title="当前配置组读取失败" description={groupError}
                action={<Button aria-label="重试读取配置组" size="small"
                  onClick={() => void loadGroup(selected)}>重试</Button>} />
            ) : null}
            {groupLoading ? <Typography.Text role="status">正在读取当前配置组…</Typography.Text> : null}
            {group?.groupCode === selected ? (
              <Card variant="borderless" className="sw-config-editor">
                <div className="sw-config-editor-head">
                  <div>
                    <Typography.Title level={4}>
                      {group.groupName}
                    </Typography.Title>
                    <Typography.Text type="secondary">
                      {group.description || '按后端元数据编辑配置项'}
                    </Typography.Text>
                  </div>
                  <Tag color={configuredCount ? 'blue' : 'default'}>
                    {configuredCount}/{group.items.length} 项已配置
                  </Tag>
                </div>
                <Form layout="vertical">
                  <Row gutter={16}>
                    {sortedItems.map((item) => (
                      <Col
                        xs={24}
                        md={item.valueType === 'BOOLEAN' ? 12 : 24}
                        key={item.key}
                      >
                        <Form.Item label={item.name} required={item.required}>
                          {renderItem(item)}
                          <Typography.Text
                            type="secondary"
                            className="sw-config-help"
                          >
                            {item.description || item.key}
                            {item.sensitive ? ' · 保存后不回显' : ''}
                          </Typography.Text>
                        </Form.Item>
                      </Col>
                    ))}
                  </Row>
                </Form>
              </Card>
            ) : !groupLoading && !groupError ? (
              <Card variant="borderless">
                <Empty description="请选择配置分组" />
              </Card>
            ) : null}
          </Col>
        </Row>
      </Spin>
    </div>
  );
}
