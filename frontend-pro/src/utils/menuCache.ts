import type { MenuTreeNode } from '@/services/superwork/api';

export type MenuCacheData = {
  menuAuth?: { paths: string[]; managedPaths: string[] };
  menuTree?: MenuTreeNode[];
  keyMatterAccess?: Record<string, unknown>;
};

const LEGACY_CACHE_PREFIXES = [
  'sw-menu-cache:',
  'sw-menu-cache:v2:',
  'sw-menu-cache:v3:',
  'sw-menu-cache:v4:',
  'sw-menu-cache:v5:',
  'sw-menu-cache:v6:',
  'sw-menu-cache:v7:',
];
const CACHE_PREFIX = 'sw-menu-cache:v8:';

const cacheKey = (username?: string) =>
  `${CACHE_PREFIX}${username || 'anonymous'}`;
export const readMenuCache = (username?: string): MenuCacheData | undefined => {
  try {
    const raw = localStorage.getItem(cacheKey(username));
    return raw ? (JSON.parse(raw) as MenuCacheData) : undefined;
  } catch {
    return undefined;
  }
};

export const writeMenuCache = (
  username: string | undefined,
  data: MenuCacheData,
) => {
  try {
    const suffix = username || 'anonymous';
    for (const prefix of LEGACY_CACHE_PREFIXES) {
      localStorage.removeItem(`${prefix}${suffix}`);
    }
    localStorage.setItem(cacheKey(username), JSON.stringify(data));
  } catch {
    /* 存储失败不影响功能 */
  }
};
