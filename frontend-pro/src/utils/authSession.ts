export const deferredStateLoaded = new Set<string>();

export const ACCOUNT_INITIAL_STATE_RESET = {
  currentUser: undefined,
  menuTree: undefined,
  menuAuth: undefined,
  keyMatterAccess: undefined,
  requirementTotal: undefined,
} as const;

export function resetDeferredStateLoaded() {
  deferredStateLoaded.clear();
}

export function clearStoredAuth() {
  localStorage.removeItem('token');
  localStorage.removeItem('refreshToken');
  localStorage.removeItem('user');
  deferredStateLoaded.clear();
}

export function clearSessionState<T extends Record<string, unknown>>(
  setInitialState?: (updater: (prev: T | undefined) => T) => unknown,
) {
  clearStoredAuth();
  if (setInitialState) {
    setInitialState((prev) => ({
      ...(prev ?? ({} as T)),
      ...ACCOUNT_INITIAL_STATE_RESET,
    }));
  }
}

export function sanitizeRedirectPath(
  raw: string | null | undefined,
  fallback = '/workbench',
): string {
  if (!raw) return fallback;
  const trimmed = raw.trim();
  if (!trimmed.startsWith('/') || trimmed.startsWith('//')) return fallback;
  if (trimmed.includes('://') || trimmed.includes('\\')) return fallback;
  const pathname = trimmed.split(/[?#]/, 1)[0];
  if (pathname === '/user/login' || pathname.startsWith('/user/login/')) {
    return fallback;
  }
  return trimmed;
}

export function buildLoginRedirectUrl(
  pathname: string,
  search = '',
  hash = '',
): string {
  if (pathname === '/user/login') return '/user/login';
  const target = `${pathname}${search}${hash}`;
  return `/user/login?redirect=${encodeURIComponent(target)}`;
}
