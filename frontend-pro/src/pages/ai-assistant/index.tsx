import {
  ArrowDownOutlined,
  CloudUploadOutlined,
  DownloadOutlined,
  MailOutlined,
  BulbOutlined,
  MessageOutlined,
  PaperClipOutlined,
  PauseOutlined,
  PlayCircleOutlined,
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
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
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
  completedAiAgentMessages,
  superworkApi,
} from '@/services/superwork/api';
import { preferredScrollBehavior, useReducedMotion } from '@/utils/motion';
import '../workbench/style.less';
import { type AttachmentReceipts, collectAttachmentReceipts, forgetAttachmentChecks } from './attachmentReceipts';
import {
  claimConversationTurn, conversationTurnPhase, forgetConversationTurn,
  markConversationTurnSent, releaseConversationTurn, watchConversationTurns,
} from './conversationTurn';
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
type Composer = { draft: string; files: Attachment[]; headerOpen: boolean };
const emptyComposer: Composer = { draft: '', files: [], headerOpen: false };
const pendingText = '上轮结果待核对。已保留收到的回复，可先在其他会话继续。';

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
  const [selectedSessionId, setSelectedSessionId] = useState<number>();
  const sessionSelection = useRef(0);
  const creatingSession = useRef(false);
  const [items, setItems] = useState<ChatItem[]>([]);
  const [models, setModels] = useState<AiAgentModelOption[]>([]);
  const [selectedModel, setSelectedModel] = useState('');
  const [connectors, setConnectors] = useState<AiConnectorStatus[]>([]);
  const [usage, setUsage] = useState<AiAgentUsageSummary>();
  const [jevStatus, setJevStatus] = useState<Pick<JevStatus, 'ready'> | null>(null);
  const [suggestions, setSuggestions] = useState<AiProactiveSuggestion[]>([]);
  const [connectorOpen, setConnectorOpen] = useState(false);
  const [composers, setComposers] = useState<Record<number, Composer>>({});
  const { draft, files, headerOpen } = active ? composers[active.id] ?? emptyComposer : emptyComposer;
  const [displayPaused, setDisplayPaused] = useState(false);
  const [loading, setLoading] = useState(false);
  const [streaming, setStreaming] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [sendFeedback, setSendFeedback] = useState<{ type: 'error' | 'warning' | 'info'; text: string }>();
  const [awayFromLatest, setAwayFromLatest] = useState(false);
  /** 深链带来的待填提示词；建好会话后再填，避免落在 disabled 的输入框里 */
  const [pendingPrefill, setPendingPrefill] = useState('');
  const [error, setError] = useState('');
  const controller = useRef<AbortController | undefined>(undefined);
  const mounted = useRef(false);
  const messageBox = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  const localSequence = useRef(0);
  const attachmentReceipts = useRef(new Map<number, AttachmentReceipts>());
  const interruptedItems = useRef(new Map<number, ChatItem[]>());
  const liveItems = useRef<ChatItem[]>([]);
  const pausedRef = useRef(false);
  const attachmentPanelId = useId();
  const reduceMotion = useReducedMotion();
  const writing = uploading || streaming;
  const busy = loading || writing;
  const turnPhase = useSyncExternalStore(watchConversationTurns,
    () => active ? conversationTurnPhase(active.id) : undefined, () => undefined);
  const pendingTurn = turnPhase === 'sent' && !streaming;
  const nextItemId = () => `local-${++localSequence.current}`;

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      ++sessionSelection.current;
      controller.current?.abort();
    };
  }, []);
  const updateComposer = (sessionId: number | undefined, patch: Partial<Composer>) => {
    if (sessionId === undefined) return;
    setComposers((current) => ({
      ...current,
      [sessionId]: { ...(current[sessionId] ?? emptyComposer), ...patch },
    }));
  };
  const updateItems = (update: (current: ChatItem[]) => ChatItem[]) => {
    const next = update(liveItems.current);
    liveItems.current = next;
    if (!pausedRef.current) setItems(next);
  };
  const resetItems = (next: ChatItem[]) => {
    pausedRef.current = false;
    setDisplayPaused(false);
    updateItems(() => next);
  };
  const toggleDisplay = () => {
    if (pausedRef.current) {
      pausedRef.current = false;
      setDisplayPaused(false);
      setItems(liveItems.current);
    } else if (streaming) {
      pausedRef.current = true;
      setDisplayPaused(true);
    }
  };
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
    if (writing || controller.current) return;
    const selection = ++sessionSelection.current;
    setSelectedSessionId(id);
    setActive(undefined);
    setSendFeedback(undefined);
    resetItems([]);
    setLoading(true);
    try {
      const session = await superworkApi.getAiAgentSession(id);
      if (selection !== sessionSelection.current || session.id !== id) return;
      resumeFollowing();
      setActive(session);
      // 未核对的本地部分回复单独保存，不能拿其它历史消息替它确认结果。
      resetItems(interruptedItems.current.get(id) ?? rebuildItems(session));
    } catch (e) {
      if (selection === sessionSelection.current) {
        message.error(e instanceof Error ? e.message : '会话加载失败');
      }
    } finally {
      if (selection === sessionSelection.current) setLoading(false);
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
    if (busy || controller.current || creatingSession.current) return;
    creatingSession.current = true;
    const selection = ++sessionSelection.current;
    setSelectedSessionId(undefined);
    setActive(undefined);
    setSendFeedback(undefined);
    resetItems([]);
    setLoading(true);
    try {
      const selected = models.find(
        (model) => `${model.provider}:${model.model}` === selectedModel,
      );
      const payload = selected ? { provider: selected.provider, model: selected.model } : {};
      const session = await superworkApi.createAiAgentSession(payload);
      if (selection === sessionSelection.current) {
        resumeFollowing();
        setSelectedSessionId(session.id);
        setActive(session);
      }
      await loadSessions();
    } catch (e) {
      if (selection === sessionSelection.current) {
        setPendingPrefill('');
        message.error(e instanceof Error ? e.message : '新建会话失败');
      }
    } finally {
      creatingSession.current = false;
      if (selection === sessionSelection.current) setLoading(false);
    }
  };
  // 深链文字在明确取得会话后才写入该会话草稿。
  useEffect(() => {
    if (!pendingPrefill || busy) return;
    if (active) {
      updateComposer(active.id, { draft: pendingPrefill });
      setPendingPrefill('');
    } else {
      void newChat();
    }
    // newChat 自己持有创建锁，依赖活动会话及等待状态即可。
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
        forgetAttachmentChecks(summary.id);
        interruptedItems.current.delete(summary.id);
        forgetConversationTurn(summary.id);
        setComposers((current) => {
          const next = { ...current };
          delete next[summary.id];
          return next;
        });
        if (selectedSessionId === summary.id) {
          ++sessionSelection.current;
          setSelectedSessionId(undefined);
          setLoading(false);
          setSendFeedback(undefined);
          setActive(undefined);
          resetItems([]);
        }
        await loadSessions();
      },
    });
  };
  const send = async (nextContent?: string) => {
    const content = (nextContent ?? draft).trim();
    if (!active || !content || busy || controller.current || pausedRef.current) return;
    const sessionId = active.id;
    const owner = claimConversationTurn(sessionId);
    if (!owner) return;
    const abort = new AbortController();
    // 同一事件循环里的按钮点击和回车也必须由同一个发送请求持有。
    controller.current = abort;
    setSendFeedback(undefined);
    setUploading(files.length > 0);
    let uploaded: Awaited<ReturnType<typeof collectAttachmentReceipts>>;
    let sending = false;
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
      uploaded = await collectAttachmentReceipts(sessionId, selected, previous,
        (file) => superworkApi.uploadAiAgentAttachment(sessionId, file, abort.signal), abort.signal);
      abort.signal.throwIfAborted();
      sending = markConversationTurnSent(sessionId, owner);
      if (!sending) return;
    } catch (error) {
      releaseConversationTurn(sessionId, owner, 'preparing');
      if (mounted.current && !abort.signal.aborted) {
        setSendFeedback({ type: 'error',
          text: error instanceof Error ? error.message : '附件未能上传，文件和消息已保留。' });
      }
      return;
    } finally {
      if (mounted.current) setUploading(false);
      if (!sending && controller.current === abort) {
        controller.current = undefined;
      }
    }

    const uploadedIds = uploaded.map((receipt) => receipt.id);
    const markers = uploaded.map(({ fileName }) => `[附件: ${fileName}]`).join(' ');
    const displayText = markers ? `${content}\n\n${markers}` : content;
    updateComposer(sessionId, emptyComposer);
    resetItems(liveItems.current);
    const userItem: ChatItem = { id: nextItemId(), role: 'user', text: displayText };
    updateItems((current) => [...current, userItem]);
    setStreaming(true);
    let assistantId = '';
    let receivedEnd = false;
    const replyIds: string[] = [];
    const startReply = () => {
      const id = nextItemId();
      assistantId = id;
      replyIds.push(id);
      updateItems((current) => [...current, { id, role: 'assistant', text: '', running: true }]);
    };
    const updateReply = (update: (item: ChatItem) => ChatItem) => {
      const id = assistantId;
      updateItems((current) => current.map((item) => item.id === id ? update(item) : item));
    };
    try {
      await superworkApi.streamAiAgentRun(
        sessionId,
        content,
        (event: AiAgentStreamEvent) => {
          if (!mounted.current || abort.signal.aborted || receivedEnd) return;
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
              updateItems((current) => [...current, { id, role: 'jev', text: '涉及写入的操作需要你确认。' }]);
            }
          } else if (event.type === 'tool_execution_start') {
            const id = nextItemId();
            const toolCallId = typeof event.toolCallId === 'string' ? event.toolCallId : id;
            updateItems((current) => [...current, {
              id, role: 'tool', text: '正在处理请求', running: true, toolCallId,
            }]);
          } else if (event.type === 'tool_execution_end') {
            const toolCallId = String(event.toolCallId || '');
            updateItems((current) => current.map((item) =>
              item.toolCallId === toolCallId && item.running
                ? { ...item, text: event.isError ? '这一步未能完成' : '这一步已完成',
                    running: false, error: event.isError === true }
                : item,
            ));
          } else if (event.type === 'run_end') {
            const messages = completedAiAgentMessages(event);
            if (!messages) {
              abort.abort();
              return;
            }
            receivedEnd = true;
            const finalReplies = messages.filter((item) => item.role === 'assistant')
              .map((item) => extractMessageText(item.content));
            const missingReplies: ChatItem[] = finalReplies.slice(replyIds.length)
              .filter(Boolean)
              .map((text) => ({ id: nextItemId(), role: 'assistant', text }));
            updateItems((current) => [...current.map((item) => {
              const index = replyIds.indexOf(item.id);
              return index < 0 ? item : { ...item, text: finalReplies[index] || item.text, running: false };
            }), ...missingReplies]);
          } else if (event.type === 'error') {
            abort.abort();
          }
        },
        abort.signal,
        uploadedIds.length ? uploadedIds : undefined,
        window.location.pathname,
      );
    } catch {
      // 连接失败以是否已收到本轮完整结束帧为准，保留已经显示的内容。
    } finally {
      if (receivedEnd) releaseConversationTurn(sessionId, owner, 'sent');
      if (controller.current === abort) controller.current = undefined;
      if (mounted.current) {
        updateItems((current) => current
          .filter((item) => item.role !== 'assistant' || item.text)
          .map((item) => item.running
            ? { ...item, running: false,
                ...(item.role === 'tool' ? { text: '这一步的结果尚未确认', uncertain: true } : {}) }
            : item));
        if (receivedEnd) {
          interruptedItems.current.delete(sessionId);
          void loadSessions();
        } else {
          interruptedItems.current.set(sessionId, liveItems.current);
          setSendFeedback({ type: 'warning', text: `回复连接已中断。${pendingText}` });
        }
        setStreaming(false);
        void loadUsage();
      }
    }
  };
  const conversationItems = sessions.map((session) => ({
    key: String(session.id),
    label: session.title || '新对话',
    extra: `${session.messageCount || 0} 条`,
    disabled: writing,
  }));
  const applyPrompt = (text: string) => {
    if (busy || controller.current) return;
    if (active) updateComposer(active.id, { draft: text });
    else setPendingPrefill(text);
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
            activeKey={selectedSessionId == null ? undefined : String(selectedSessionId)}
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
                {sessions.find((session) => session.id === active?.id)?.title || active?.title || 'AI 助手'}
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
            ) : pendingTurn ? <Alert type="warning" title={pendingText} showIcon /> : null}
            {displayPaused ? (
              <span role="status" className="sw-ai-upload-status">
                {streaming ? '已暂停显示，AI 助手仍在回复。'
                  : pendingTurn ? '可继续显示已接收的部分。' : '本轮已结束，可继续显示。'}
              </span>
            ) : null}
            {uploading ? (
              <span role="status" className="sw-ai-upload-status">正在上传附件</span>
            ) : turnPhase === 'preparing' ? (
              <span role="status" className="sw-ai-upload-status">此会话的上次发送正在收尾。</span>
            ) : null}
            <Suggestion
              items={slashSuggestions}
              onSelect={(value) => {
                if (!busy) updateComposer(active?.id, { draft: value });
              }}
            >
              {({ onTrigger, onKeyDown }) => (
                <Sender
                  value={draft}
                  onChange={(value) => {
                    updateComposer(active?.id, { draft: value });
                    if (value === '/') onTrigger();
                    else if (!value.startsWith('/')) onTrigger(false);
                  }}
                  onKeyDown={onKeyDown}
                  loading={streaming}
                  disabled={!active}
                  readOnly={uploading || loading}
                  suffix={(_, { components }) => {
                    if (uploading || loading) {
                      return <Button type="text" disabled loading aria-label="正在处理上一次操作" />;
                    }
                    if (streaming || displayPaused) {
                      return (
                        <Button type="text" onClick={toggleDisplay}
                          icon={displayPaused ? <PlayCircleOutlined /> : <PauseOutlined />}
                          aria-label={displayPaused ? '继续显示回复' : '暂停显示回复'} />
                      );
                    }
                    return <components.SendButton aria-label="发送消息" disabled={turnPhase !== undefined} />;
                  }}
                  onSubmit={(value) => void send(value)}
                  placeholder={
                    active
                      ? '输入问题，/ 唤起快捷指令；Enter 发送'
                      : loading ? '正在加载会话…' : '先新建或选择一个会话'
                  }
                  autoSize={{ minRows: 2, maxRows: 7 }}
                  style={{ width: '100%', maxWidth: 940 }}
                  header={
                    <Sender.Header
                      title="附件"
                      open={headerOpen}
                      onOpenChange={(open) => updateComposer(active?.id, { headerOpen: open })}
                      forceRender
                      styles={{ content: { padding: 0 } }}
                    >
                      <div id={attachmentPanelId} aria-hidden={!headerOpen}>
                        <Attachments
                          disabled={busy}
                          beforeUpload={() => false}
                          items={files}
                          onChange={({ fileList }) => updateComposer(active?.id, { files: fileList })}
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
                        disabled={busy || !active}
                        onClick={() => updateComposer(active?.id, { headerOpen: !headerOpen })}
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
