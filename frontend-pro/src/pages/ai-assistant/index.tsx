import {
  ArrowDownOutlined,
  CloudUploadOutlined,
  DownloadOutlined,
  MailOutlined,
  BulbOutlined,
  MessageOutlined,
  PaperClipOutlined,
  SearchOutlined,
  UserOutlined,
} from '@ant-design/icons';
import {
  Actions,
  Attachments,
  Bubble,
  Conversations,
  Prompts,
  Sender,
  Suggestion,
  ThoughtChain,
  Welcome,
  XProvider,
} from '@ant-design/x';
import type { Attachment } from '@ant-design/x/es/attachments';
import type { BubbleItemType } from '@ant-design/x/es/bubble/interface';
import XMarkdown from '@ant-design/x-markdown';
import '@ant-design/x-markdown/es/XMarkdown/index.css';
import {
  Alert,
  Avatar,
  Badge,
  Button,
  Modal,
  message,
  Select,
  Space,
  Tag,
  Typography,
} from 'antd';
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import {
  type AiAgentMessage,
  type AiAgentModelOption,
  type AiAgentSession,
  type AiAgentSessionSummary,
  type AiAgentStreamEvent,
  type AiAgentUsageSummary,
  type AiConnectorStatus,
  type AiProactiveSuggestion,
  type JevStatus,
  superworkApi,
} from '@/services/superwork/api';
import { preferredScrollBehavior, useReducedMotion } from '@/utils/motion';
import '../workbench/style.less';
import { type AttachmentReceipts, collectAttachmentReceipts } from './attachmentReceipts';
import { extractMessageText } from './messages';
import './style.less';

type ChatItem = {
  id: string;
  role: 'user' | 'assistant' | 'tool' | 'jev';
  text: string;
  running?: boolean;
  error?: boolean;
  uncertain?: boolean;
  toolCallId?: string;
};
const welcomePrompts = [
  {
    key: 'hours',
    icon: <SearchOutlined />,
    label: '工时填报分析',
    description: '帮我分析一下我最近三个月的工时填报情况',
  },
  {
    key: 'mail',
    icon: <MailOutlined />,
    label: '搜索邮件',
    description: '搜索一下最近关于项目验收的邮件',
  },
  {
    key: 'yunxiao',
    icon: <MessageOutlined />,
    label: '查云效工作项',
    description: '我名下有哪些进行中的云效工作项？',
  },
  {
    key: 'yuque',
    icon: <SearchOutlined />,
    label: '搜语雀文档',
    description: '在语雀里搜一下新员工入职指引',
  },
];
const slashSuggestions = welcomePrompts.map((item) => ({
  label: String(item.label),
  value: String(item.description),
  icon: item.icon,
  extra: item.label,
}));

export default function AiAssistantPage() {
  const [sessions, setSessions] = useState<AiAgentSessionSummary[]>([]);
  const [active, setActive] = useState<AiAgentSession>();
  const [items, setItems] = useState<ChatItem[]>([]);
  const [models, setModels] = useState<AiAgentModelOption[]>([]);
  const [selectedModel, setSelectedModel] = useState('');
  const [connectors, setConnectors] = useState<AiConnectorStatus[]>([]);
  const [usage, setUsage] = useState<AiAgentUsageSummary>();
  const [jevStatus, setJevStatus] = useState<Pick<JevStatus, 'ready'> | null>(null);
  const [suggestions, setSuggestions] = useState<AiProactiveSuggestion[]>([]);
  const [connectorOpen, setConnectorOpen] = useState(false);
  const [draft, setDraft] = useState('');
  const [files, setFiles] = useState<Attachment[]>([]);
  const [headerOpen, setHeaderOpen] = useState(false);
  const [loading, setLoading] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [streaming, setStreaming] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [sendFeedback, setSendFeedback] = useState<{ type: 'error' | 'warning' | 'info'; text: string }>();
  const [awayFromLatest, setAwayFromLatest] = useState(false);
  /** 深链带来的待填提示词；建好会话后再填，避免落在 disabled 的输入框里 */
  const [pendingPrefill, setPendingPrefill] = useState('');
  const [error, setError] = useState('');
  const controller = useRef<AbortController | undefined>(undefined);
  const messageBox = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  const localSequence = useRef(0);
  const attachmentReceipts = useRef(new Map<number, AttachmentReceipts>());
  const attachmentPanelId = useId();
  const reduceMotion = useReducedMotion();
  const busy = loading || uploading || streaming || syncing;
  const nextItemId = () => `local-${++localSequence.current}`;
  const trackMessageScroll = () => {
    const box = messageBox.current;
    if (!box) return;
    const atBottom = box.scrollHeight - box.clientHeight - box.scrollTop <= 24;
    followLatest.current = atBottom;
    setAwayFromLatest(!atBottom);
  };
  const resumeFollowing = () => {
    followLatest.current = true;
    setAwayFromLatest(false);
  };
  const jumpToLatest = () => {
    const box = messageBox.current;
    if (!box) return;
    box.scrollTo({ top: box.scrollHeight, behavior: preferredScrollBehavior() });
  };
  const loadSessions = useCallback(async () => {
    try {
      setError('');
      setSessions(await superworkApi.getAiAgentSessions());
    } catch (e) {
      setError(e instanceof Error ? e.message : '会话列表加载失败');
    }
  }, []);
  const loadSuggestions = useCallback(async () => {
    try {
      setSuggestions(await superworkApi.getAiProactiveSuggestions());
    } catch {
      setSuggestions([]);
    }
  }, []);
  /** 点「去做」：标记已处理，把提示词交给 pendingPrefill（无会话时先建会话再填，避免禁用输入框）。 */
  const useSuggestion = async (suggestion: AiProactiveSuggestion) => {
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    setPendingPrefill(suggestion.prompt);
    void superworkApi.acceptAiProactive(suggestion.id).catch(() => undefined);
  };
  /** 去页面处理：深链到具体周报/事项（详情抽屉或周报抽屉已就位）。 */
  const openSuggestionTarget = (suggestion: AiProactiveSuggestion) => {
    if (!suggestion.targetPath) return;
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    void superworkApi.acceptAiProactive(suggestion.id).catch(() => undefined);
    window.location.href = suggestion.targetPath;
  };
  /** 不发到手机上也行：一键把今天的建议推到自己的企业微信。 */
  const pushToWecom = async () => {
    try {
      const result = await superworkApi.pushAiProactive();
      if (result.status === 'SENT') {
        message.success('已推送到企业微信，打开即可继续对话');
      } else {
        message.info(result.reason || '暂无可推送内容');
      }
    } catch (e) {
      message.error(e instanceof Error ? e.message : '推送失败');
    }
  };
  const dismissSuggestion = async (suggestion: AiProactiveSuggestion) => {
    setSuggestions((current) =>
      current.filter((item) => item.id !== suggestion.id),
    );
    void superworkApi.dismissAiProactive(suggestion.id).catch(() => undefined);
  };
  const loadUsage = useCallback(async () => {
    try {
      setUsage(await superworkApi.getAiAgentUsage());
    } catch {
      setUsage(undefined);
    }
  }, []);
  useEffect(() => {
    // 通知中心/企微/工作台深链：?prefill=… 先存起来，等会话就绪再填（否则 Sender 是 disabled）
    const prefill = new URLSearchParams(window.location.search).get('prefill');
    if (prefill) {
      setPendingPrefill(prefill);
      window.history.replaceState(
        {},
        '',
        window.location.pathname + window.location.hash,
      );
    }
  }, []);
  useEffect(() => {
    void Promise.all([
      loadSessions(),
      loadUsage(),
      loadSuggestions(),
      superworkApi
        .getAssistantModels()
        .then((list) => {
          setModels(list);
          if (list[0]) setSelectedModel(`${list[0].provider}:${list[0].model}`);
        })
        .catch(() => undefined),
      superworkApi
        .getAiAgentConnectors()
        .then(setConnectors)
        .catch(() => undefined),
      superworkApi
        .getJevStatus()
        .then(setJevStatus)
        .catch(() => undefined),
    ]);
  }, [loadSessions, loadUsage, loadSuggestions]);
  useLayoutEffect(() => {
    if (followLatest.current && messageBox.current) {
      messageBox.current.scrollTop = messageBox.current.scrollHeight;
    }
  }, [items]);
  const openSession = async (id: number) => {
    if (busy || controller.current) return;
    setLoading(true);
    try {
      const session = await superworkApi.getAiAgentSession(id);
      resumeFollowing();
      setSendFeedback(undefined);
      setActive(session);
      setItems(rebuildItems(session));
    } catch (e) {
      message.error(e instanceof Error ? e.message : '会话加载失败');
    } finally {
      setLoading(false);
    }
  };
  const rebuildItems = (session: AiAgentSession): ChatItem[] =>
    session.messages.reduce<ChatItem[]>(
      (result, item: AiAgentMessage, index) => {
        if (item.role === 'user')
          result.push({
            id: `m-${index}`,
            role: 'user',
            text: extractMessageText(item.content),
          });
        else if (item.role === 'assistant')
          result.push({
            id: `m-${index}`,
            role: 'assistant',
            text: extractMessageText(item.content),
          });
        return result;
      },
      [],
    );
  const newChat = async () => {
    if (busy || controller.current) return;
    setLoading(true);
    try {
      const selected = models.find(
        (model) => `${model.provider}:${model.model}` === selectedModel,
      );
      const payload = selected
        ? { provider: selected.provider, model: selected.model }
        : {};
      const session = await superworkApi.createAiAgentSession(payload);
      resumeFollowing();
      setSendFeedback(undefined);
      setActive(session);
      setItems([]);
      await loadSessions();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '新建会话失败');
    } finally {
      setLoading(false);
    }
  };
  // 提示词落地：?prefill= 深链与建议条「去做」共用。没有会话就先建一个，
  // 否则 Sender 的 disabled={!active} 会锁住输入框，用户看到文字却按不动、回车无效。
  useEffect(() => {
    if (!pendingPrefill || busy) return;
    setDraft(pendingPrefill);
    setPendingPrefill('');
    if (!active) void newChat();
    // 只在有待填提示词（或会话就绪回填）时触发；newChat 每渲染都是新函数，列为依赖会重复建会话
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pendingPrefill, active, busy]);
  const deleteSession = (summary: AiAgentSessionSummary) => {
    Modal.confirm({
      title: '删除会话',
      content: `确定删除「${summary.title || '新对话'}」吗？`,
      okText: '删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        await superworkApi.deleteAiAgentSession(summary.id);
        attachmentReceipts.current.delete(summary.id);
        if (active?.id === summary.id) {
          setSendFeedback(undefined);
          setActive(undefined);
          setItems([]);
        }
        await loadSessions();
      },
    });
  };
  const resyncSession = async (sessionId: number, previousMessages: number) => {
    setSyncing(true);
    try {
      const latest = await superworkApi.getAiAgentSession(sessionId);
      setActive(latest);
      if (latest.messages.slice(previousMessages).every((item) => item.role !== 'assistant')) {
        setSendFeedback({ type: 'warning', text: '会话记录尚未更新，已保留当前回复。' });
      }
      await loadSessions();
    } catch {
      setSendFeedback({ type: 'warning', text: '会话记录暂时无法同步，已保留当前回复。' });
    } finally {
      setSyncing(false);
    }
  };

  const send = async (nextContent?: string) => {
    const content = (nextContent ?? draft).trim();
    if (!active || !content || busy || controller.current) return;
    const abort = new AbortController();
    // 同一事件循环里的按钮点击和回车也必须由同一个发送请求持有。
    controller.current = abort;
    setSendFeedback(undefined);
    setUploading(files.length > 0);
    const sessionId = active.id;
    let uploaded: Awaited<ReturnType<typeof collectAttachmentReceipts>>;
    try {
      const selected = files.map((file) => {
        if (!file.originFileObj || file.status === 'error') {
          throw new Error(`无法读取「${file.name}」，请重新选择或移除该附件。`);
        }
        return file.originFileObj;
      });
      let previous = attachmentReceipts.current.get(sessionId);
      if (!previous) {
        previous = new WeakMap();
        attachmentReceipts.current.set(sessionId, previous);
      }
      uploaded = await collectAttachmentReceipts(selected, previous,
        (file) => superworkApi.uploadAiAgentAttachment(sessionId, file));
    } catch (error) {
      setSendFeedback({ type: 'error', text: error instanceof Error ? error.message : '附件未能上传，文件和消息已保留。' });
      controller.current = undefined;
      return;
    } finally {
      setUploading(false);
    }

    const uploadedIds = uploaded.map((receipt) => receipt.id);
    const markers = uploaded.map(({ fileName }) => `[附件: ${fileName}]`).join(' ');
    const displayText = markers ? `${content}\n\n${markers}` : content;
    setDraft('');
    setFiles([]);
    setHeaderOpen(false);
    const userItem: ChatItem = { id: nextItemId(), role: 'user', text: displayText };
    setItems((current) => [...current, userItem]);
    setStreaming(true);
    let assistantId = '';
    let streamFailed = false;
    let receivedEnd = false;
    const startReply = () => {
      const id = nextItemId();
      assistantId = id;
      setItems((current) => [...current, { id, role: 'assistant', text: '', running: true }]);
    };
    const updateReply = (update: (item: ChatItem) => ChatItem) => {
      const id = assistantId;
      setItems((current) => current.map((item) => item.id === id ? update(item) : item));
    };
    try {
      await superworkApi.streamAiAgentRun(
        sessionId,
        content,
        (event: AiAgentStreamEvent) => {
          if (abort.signal.aborted) return;
          if (event.type === 'message_start') {
            startReply();
          } else if (event.type === 'message_delta') {
            const delta = event.delta as { type?: string; text?: string } | undefined;
            const text = delta?.text;
            if (delta?.type !== 'thinking_delta' && text) {
              if (!assistantId) startReply();
              updateReply((item) => ({ ...item, text: item.text + text }));
            }
          } else if (event.type === 'message_end') {
            const finalText = extractMessageText((event.message as AiAgentMessage | undefined)?.content);
            if (!assistantId && finalText) startReply();
            if (assistantId) updateReply((item) => ({ ...item, text: finalText || item.text, running: false }));
            assistantId = '';
          } else if (event.type === 'jev_decision') {
            setJevStatus({ ready: Boolean(event.ready) });
            if (event.writeLikely) {
              const id = nextItemId();
              setItems((current) => [...current, { id, role: 'jev', text: '涉及写入的操作需要你确认。' }]);
            }
          } else if (event.type === 'tool_execution_start') {
            const id = nextItemId();
            const toolCallId = typeof event.toolCallId === 'string' ? event.toolCallId : id;
            setItems((current) => [...current, {
              id, role: 'tool', text: '正在处理请求', running: true, toolCallId,
            }]);
          } else if (event.type === 'tool_execution_end') {
            const toolCallId = String(event.toolCallId || '');
            setItems((current) => current.map((item) =>
              item.toolCallId === toolCallId && item.running
                ? { ...item, text: event.isError ? '这一步未能完成' : '这一步已完成',
                    running: false, error: event.isError === true }
                : item,
            ));
          } else if (event.type === 'run_end') {
            receivedEnd = true;
          } else if (event.type === 'error') {
            streamFailed = true;
            abort.abort();
          }
        },
        abort.signal,
        uploadedIds.length ? uploadedIds : undefined,
        window.location.pathname,
      );
      if (!abort.signal.aborted && receivedEnd) {
        setStreaming(false);
        await resyncSession(sessionId, active.messages.length);
      }
    } catch {
      streamFailed = !abort.signal.aborted || streamFailed;
    } finally {
      if (streamFailed || (!abort.signal.aborted && !receivedEnd)) {
        setSendFeedback({ type: 'error', text: '回复中断，已保留你的消息和已收到的回复。' });
      } else if (abort.signal.aborted) {
        setSendFeedback({ type: 'info', text: '已停止接收回复，已保留你的消息和已收到的回复。' });
      }
      setItems((current) => current
        .filter((item) => item.role !== 'assistant' || item.text)
        .map((item) => item.running
          ? { ...item, running: false,
              ...(item.role === 'tool' ? { text: '这一步的结果尚未确认', uncertain: true } : {}) }
          : item));
      setStreaming(false);
      controller.current = undefined;
      void loadUsage();
    }
  };
  const stop = () => controller.current?.abort();
  const conversationItems = sessions.map((session) => ({
    key: String(session.id),
    label: session.title || '新对话',
    extra: `${session.messageCount || 0} 条`,
    disabled: busy,
  }));
  const applyPrompt = (text: string) => {
    if (busy || controller.current) return;
    setDraft(text);
    if (!active) void newChat();
  };
  const bubbleItems: BubbleItemType[] = items.map((item) => {
    if (item.role === 'tool' || item.role === 'jev') {
      return {
        key: item.id,
        role: 'tool',
        content: item.text,
        contentRender: () => (
          <ThoughtChain
            items={[{
              key: item.id,
              title: item.role === 'jev' ? '操作确认' : '处理进度',
              description: item.text,
              status: item.running ? 'loading' : item.uncertain ? undefined : item.error ? 'error' : 'success',
              blink: !reduceMotion && Boolean(item.running),
            }]}
          />
        ),
      };
    }
    const bubble: BubbleItemType = {
      key: item.id,
      role: item.role === 'user' ? 'user' : 'ai',
      content: item.text,
      loading: Boolean(item.running && !item.text),
      status: item.running ? 'updating' : 'success',
    };
    if (item.text) {
      bubble.footer = (
        <Actions
          items={[{ key: 'copy', label: '复制' }]}
          onClick={({ key }) => {
            if (key !== 'copy') return;
            void navigator.clipboard.writeText(item.text);
            message.success('已复制');
          }}
        />
      );
    }
    return bubble;
  });
  const roleConfig = {
    user: {
      placement: 'end' as const,
      avatar: <Avatar icon={<UserOutlined />} />,
    },
    ai: {
      placement: 'start' as const,
      avatar: <Avatar icon={<MessageOutlined />} />,
      contentRender: (content: string, info: { status?: string; loading?: boolean }) => {
        if (info?.loading || !content) return undefined;
        return (
          <XMarkdown
            streaming={{
              hasNextChunk: info?.status === 'updating',
              enableAnimation: !reduceMotion,
            }}
          >
            {content}
          </XMarkdown>
        );
      },
    },
    tool: {
      placement: 'start' as const,
      variant: 'borderless' as const,
    },
  };
  const connectorTag = (status: string) =>
    status === 'READY'
      ? 'success'
      : status === 'NOT_CONFIGURED'
        ? 'warning'
        : 'default';
  const exportSession = async () => {
    if (!active) {
      return;
    }
    try {
      const markdown = await superworkApi.exportAiAgentSession(active.id);
      const blob = new Blob([markdown], { type: 'text/markdown;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = `ai-session-${active.id}.md`;
      link.click();
      URL.revokeObjectURL(url);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '导出失败');
    }
  };


  return (
    <div className="sw-page sw-ai-assistant">
      <XProvider>
      <div className="sw-ai-layout">
        <aside className="sw-ai-sidebar">
          <Conversations
            items={conversationItems}
            activeKey={active ? String(active.id) : undefined}
            onActiveChange={(key) => {
              void openSession(Number(key));
            }}
            creation={{
              label: '新建对话',
              disabled: busy,
              onClick: () => void newChat(),
            }}
            menu={(conversation) => ({
              items: [{ key: 'delete', label: '删除', danger: true, disabled: busy }],
              onClick: ({ key }) => {
                if (key !== 'delete') return;
                const summary = sessions.find(
                  (session) => String(session.id) === conversation.key,
                );
                if (summary) deleteSession(summary);
              },
            })}
            styles={{ root: { height: '100%' } }}
          />
        </aside>
        <main className="sw-ai-main">
          <div className="sw-ai-header">
            <div>
              <Typography.Title level={4}>
                {active?.title || 'AI 助手'}
              </Typography.Title>
              <Typography.Text type="secondary">
                梳理需求、分析数据、检索邮件与知识库
              </Typography.Text>
            </div>
            <Space wrap>
              {usage && usage.totalRuns > 0 && (
                <Typography.Text type="secondary">
                  近 30 天使用 {usage.monthRuns} 次
                </Typography.Text>
              )}
              {jevStatus ? (
                <Tag color={jevStatus.ready ? 'green' : 'orange'}>
                  {jevStatus.ready ? '操作校验已就绪' : '写入前仍需确认'}
                </Tag>
              ) : null}
              <Button
                size="small"
                icon={<DownloadOutlined />}
                disabled={!active}
                onClick={() => void exportSession()}
              >
                导出
              </Button>
              <Select
                size="small"
                value={selectedModel || undefined}
                onChange={setSelectedModel}
                disabled={busy}
                placeholder="选择模型"
                options={models.map((model) => ({
                  value: `${model.provider}:${model.model}`,
                  label: `${model.label} · ${model.model}`,
                }))}
              />
              <Button
                size="small"
                disabled={busy}
                onClick={() => setConnectorOpen(true)}
              >
                连接器
              </Button>
            </Space>
          </div>
          {error && <Alert type="error" message={error} showIcon />}
          {suggestions.length > 0 && (
            <div className="sw-ai-suggestions">
              <Space size={8}>
                <Typography.Text type="secondary">
                  现在可以做（也可
                  <Typography.Link onClick={() => void pushToWecom()}>
                    发到企业微信
                  </Typography.Link>
                  ，不登录也能收到）
                </Typography.Text>
              </Space>
              {suggestions.slice(0, 3).map((suggestion) => (
                <div key={suggestion.id} className="sw-ai-suggestion">
                  <span className="sw-ai-suggestion-text">
                    <Typography.Text strong>
                      <BulbOutlined /> {suggestion.title}
                    </Typography.Text>
                    {suggestion.body && (
                      <Typography.Text type="secondary" ellipsis>
                        {suggestion.body}
                      </Typography.Text>
                    )}
                  </span>
                  <Space size={4}>
                    <Button
                      size="small"
                      type="primary"
                      ghost
                      disabled={busy}
                      onClick={() => void useSuggestion(suggestion)}
                    >
                      去做
                    </Button>
                    {suggestion.targetPath && (
                      <Button
                        size="small"
                        type="text"
                        onClick={() => openSuggestionTarget(suggestion)}
                      >
                        去处理
                      </Button>
                    )}
                    <Button
                      size="small"
                      type="text"
                      onClick={() => void dismissSuggestion(suggestion)}
                    >
                      忽略
                    </Button>
                  </Space>
                </div>
              ))}
            </div>
          )}
          <div className="sw-ai-transcript">
            <div className="sw-ai-messages" ref={messageBox} onScroll={trackMessageScroll}
              role="region" aria-label="对话消息">
              {!active || !items.length ? (
                <div className="sw-ai-welcome">
                  <Welcome
                    icon={<Avatar size={56} icon={<MessageOutlined />} />}
                    title="AI 助手"
                    description="梳理需求、分析数据、检索邮件与知识库。选择会话或从常用问题开始。"
                  />
                  <Prompts
                    title="试试这些问题"
                    items={welcomePrompts}
                    wrap
                    onItemClick={({ data }) =>
                      applyPrompt(String(data.description || data.label || ''))
                    }
                    styles={{ list: { width: 'min(640px, 100%)' } }}
                  />
                </div>
              ) : (
                <Bubble.List
                  items={bubbleItems}
                  role={roleConfig}
                  autoScroll={false}
                  styles={{ root: { maxWidth: 940, maxHeight: 'none', flex: '0 0 auto' },
                    scroll: { maxHeight: 'none', overflow: 'visible' } }}
                />
              )}
            </div>
            {awayFromLatest ? (
              <Button className="sw-ai-latest" icon={<ArrowDownOutlined />} onClick={jumpToLatest}>
                回到最新
              </Button>
            ) : null}
          </div>
          <div className="sw-ai-composer">
            {sendFeedback ? (
              <Alert type={sendFeedback.type} title={sendFeedback.text} showIcon />
            ) : null}
            {uploading ? <span role="status" className="sw-ai-upload-status">正在上传附件</span> : null}
            <Suggestion
              items={slashSuggestions}
              onSelect={(value) => {
                if (!busy) setDraft(value);
              }}
            >
              {({ onTrigger, onKeyDown }) => (
                <Sender
                  value={draft}
                  onChange={(value) => {
                    setDraft(value);
                    if (value === '/') onTrigger();
                    else if (!value.startsWith('/')) onTrigger(false);
                  }}
                  onKeyDown={onKeyDown}
                  loading={streaming}
                  disabled={!active}
                  readOnly={uploading || syncing || loading}
                  suffix={(_, { components }) => {
                    if (uploading || syncing || loading) {
                      return <Button type="text" disabled loading aria-label="正在处理上一次操作" />;
                    }
                    return streaming ? <components.LoadingButton aria-label="停止接收回复" />
                      : <components.SendButton aria-label="发送消息" />;
                  }}
                  onSubmit={(value) => void send(value)}
                  onCancel={stop}
                  placeholder={
                    active
                      ? syncing
                        ? '正在同步会话…'
                        : '输入问题，/ 唤起快捷指令；Enter 发送'
                      : '先新建或选择一个会话'
                  }
                  autoSize={{ minRows: 2, maxRows: 7 }}
                  style={{ width: '100%', maxWidth: 940 }}
                  header={
                    <Sender.Header
                      title="附件"
                      open={headerOpen}
                      onOpenChange={setHeaderOpen}
                      forceRender
                      styles={{ content: { padding: 0 } }}
                    >
                      <div id={attachmentPanelId} aria-hidden={!headerOpen}>
                        <Attachments
                          disabled={busy}
                          beforeUpload={() => false}
                          items={files}
                          onChange={({ fileList }) => setFiles(fileList)}
                          placeholder={(type) =>
                            type === 'drop'
                              ? { title: '拖拽文件到这里' }
                              : {
                                  icon: <CloudUploadOutlined />,
                                  title: '上传文件',
                                  description: '文本类附件正文会随问题发给助手，文件保留在会话里',
                                }
                          }
                        />
                      </div>
                    </Sender.Header>
                  }
                  prefix={
                    <Badge dot={files.length > 0 && !headerOpen}>
                      <Button
                        type="text"
                        icon={<PaperClipOutlined />}
                        aria-label="附件"
                        aria-expanded={headerOpen}
                        aria-controls={attachmentPanelId}
                        disabled={busy}
                        onClick={() => setHeaderOpen((open) => !open)}
                      />
                    </Badge>
                  }
                />
              )}
            </Suggestion>
          </div>
        </main>
      </div>
      <Modal
        title="AI 连接器"
        open={connectorOpen}
        onCancel={() => setConnectorOpen(false)}
        footer={null}
      >
        {connectors.map((connector) => (
          <div className="sw-ai-connector" key={connector.code}>
            <Space>
              <Typography.Text strong>{connector.name}</Typography.Text>
              <Tag color={connectorTag(connector.status)}>
                {connector.status === 'READY'
                  ? '已就绪'
                  : connector.status === 'NOT_CONFIGURED'
                    ? '未配置'
                    : connector.status}
              </Tag>
            </Space>
            <Typography.Text type="secondary">{connector.hint}</Typography.Text>
          </div>
        ))}
      </Modal>
      </XProvider>
    </div>
  );
}
