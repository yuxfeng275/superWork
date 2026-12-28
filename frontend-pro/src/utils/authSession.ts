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

const AUTH_REDIRECT_EXCLUDED_PATHS = ['/user/login', '/login', '/change-password'];

function isAuthRedirectExcludedPath(pathname: string): boolean {
  return AUTH_REDIRECT_EXCLUDED_PATHS.some(
    (excluded) => pathname === excluded || pathname.startsWith(`${excluded}/`),
  );
}

export function sanitizeRedirectPath(
  raw: string | null | undefined,
  fallback = '/workbench',
): string {
  if (!raw) return fallback;
  if (/[\u0000-\u001f\u007f]/.test(raw)) return fallback;
  const trimmed = raw.trim();
  if (!trimmed.startsWith('/') || trimmed.startsWith('//')) return fallback;
  if (trimmed.includes('://') || trimmed.includes('\\')) return fallback;
  const pathname = trimmed.split(/[?#]/, 1)[0];
  if (isAuthRedirectExcludedPath(pathname)) {
    return fallback;
  }
  return trimmed;
}

export function buildLoginRedirectUrl(
  pathname: string,
  search = '',
  hash = '',
): string {
  if (isAuthRedirectExcludedPath(pathname)) return '/user/login';
  const target = `${pathname}${search}${hash}`;
  return `/user/login?redirect=${encodeURIComponent(target)}`;
}
