const internalActions: ReadonlyArray<readonly [RegExp, string]> = [
  [/^\/(?:requirements|requirements-standalone)\/\d+\/?$/, '查看需求'],
  [/^\/requirements\/?$/, '打开需求管理'],
  [/^\/meetings\/\d+\/?$/, '查看会议'],
  [/^\/meetings\/?$/, '打开会议管理'],
  [/^\/quotations\/\d+\/?$/, '查看报价单'],
  [/^\/quotations\/?$/, '打开报价单'],
  [/^\/tasks\/?$/, '查看任务'],
  [/^\/todos\/?$/, '查看待办'],
  [/^\/defects\/?$/, '查看缺陷'],
  [/^\/projects\/?$/, '查看项目'],
  [/^\/key-matters\/?$/, '查看大事儿'],
  [/^\/weekly-report\/?$/, '查看周报'],
  [/^\/emails\/?$/, '查看邮件'],
  [/^\/opportunities\/?$/, '查看商机'],
  [/^\/confirmations\/?$/, '查看待确认事项'],
  [/^\/ai-runs\/?$/, '查看 AI 运行'],
];

export function briefLink(value: unknown, origin: string) {
  if (typeof value !== 'string') return undefined;
  const raw = value.trim();
  if (/[\u0000-\u001f\u007f\\]/.test(raw) || raw.startsWith('//') ||
      (!raw.startsWith('/') && !/^https?:\/\//i.test(raw))) return undefined;

  try {
    const url = raw.startsWith('/') ? new URL(raw, origin) : new URL(raw);
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return undefined;
    if (url.origin === origin) {
      const label = internalActions.find(([path]) => path.test(url.pathname))?.[1];
      if (!label) return undefined;
      const path = url.pathname.replace(/\/$/, '');
      return { internal: true, href: path + url.search + url.hash, label };
    }
    return { internal: false, href: url.href, label: `打开外部资料（${url.hostname}）` };
  } catch {
    return undefined;
  }
}
