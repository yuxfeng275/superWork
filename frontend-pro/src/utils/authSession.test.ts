import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import routes from '../../config/routes';
import { superworkApi } from '@/services/superwork/api';
import {
  buildLoginRedirectUrl,
  clearSessionState,
  deferredStateLoaded,
  sanitizeRedirectPath,
} from './authSession';

describe('authSession & redirect security', () => {
  beforeEach(() => {
    localStorage.clear();
    deferredStateLoaded.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('sanitizes redirect paths to safe internal relative paths only', () => {
    expect(sanitizeRedirectPath('/requirements?page=2')).toBe(
      '/requirements?page=2',
    );
    expect(sanitizeRedirectPath('/workbench#top')).toBe('/workbench#top');
    expect(sanitizeRedirectPath('https://evil.example/phish')).toBe(
      '/workbench',
    );
    expect(sanitizeRedirectPath('//evil.example/phish')).toBe('/workbench');
    expect(sanitizeRedirectPath('javascript:alert(1)')).toBe('/workbench');
    expect(sanitizeRedirectPath('/user/login')).toBe('/workbench');
    expect(sanitizeRedirectPath('/user/login?redirect=/workbench')).toBe(
      '/workbench',
    );
    expect(sanitizeRedirectPath('/login')).toBe('/workbench');
    expect(sanitizeRedirectPath('/login/sso')).toBe('/workbench');
    expect(sanitizeRedirectPath('/change-password')).toBe('/workbench');
    expect(sanitizeRedirectPath('/change-password/step')).toBe('/workbench');
    expect(sanitizeRedirectPath('/workbench\r\n')).toBe('/workbench');
    expect(sanitizeRedirectPath('/workbench\u0000evil')).toBe('/workbench');
    expect(sanitizeRedirectPath('/workbench\u007f')).toBe('/workbench');
    expect(sanitizeRedirectPath('/\\evil')).toBe('/workbench');
    expect(sanitizeRedirectPath('')).toBe('/workbench');
    expect(sanitizeRedirectPath(null)).toBe('/workbench');
  });

  it('builds 401 login redirect url with pathname + search and avoids self-nesting', () => {
    expect(buildLoginRedirectUrl('/project-profit', '?year=2026')).toBe(
      `/user/login?redirect=${encodeURIComponent('/project-profit?year=2026')}`,
    );
    expect(buildLoginRedirectUrl('/user/login', '?redirect=%2Fworkbench')).toBe(
      '/user/login',
    );
    expect(buildLoginRedirectUrl('/user/login/callback')).toBe('/user/login');
    expect(buildLoginRedirectUrl('/login', '?a=1')).toBe('/user/login');
    expect(buildLoginRedirectUrl('/login/sso')).toBe('/user/login');
    expect(buildLoginRedirectUrl('/change-password')).toBe('/user/login');
    expect(buildLoginRedirectUrl('/change-password/done')).toBe('/user/login');
  });

  it('clears localStorage, deferredStateLoaded, and all account initialState fields', () => {
    localStorage.setItem('token', 't-1');
    localStorage.setItem('refreshToken', 'r-1');
    localStorage.setItem('user', JSON.stringify({ id: 1, username: 'alice' }));
    deferredStateLoaded.add('alice');

    let state: Record<string, unknown> = {
      settings: { navTheme: 'light' },
      currentUser: { id: 1, username: 'alice' },
      menuTree: [{ id: 1, name: '工作台' }],
      menuAuth: { paths: ['/workbench'], managedPaths: ['/workbench'] },
      keyMatterAccess: { canAccess: true },
      requirementTotal: 12,
    };

    clearSessionState((updater) => {
      state = updater(state);
    });

    expect(localStorage.getItem('token')).toBeNull();
    expect(localStorage.getItem('refreshToken')).toBeNull();
    expect(localStorage.getItem('user')).toBeNull();
    expect(deferredStateLoaded.size).toBe(0);
    expect(state.currentUser).toBeUndefined();
    expect(state.menuTree).toBeUndefined();
    expect(state.menuAuth).toBeUndefined();
    expect(state.keyMatterAccess).toBeUndefined();
    expect(state.requirementTotal).toBeUndefined();
    expect(state.settings).toEqual({ navTheme: 'light' });
  });

  it('getCurrentUser returns null when token is missing even if user exists in localStorage', async () => {
    localStorage.setItem(
      'user',
      JSON.stringify({ id: 1, username: 'alice', realName: 'Alice', role: 'STAFF' }),
    );
    expect(await superworkApi.getCurrentUser()).toBeNull();

    localStorage.setItem('token', 'valid-token');
    expect(await superworkApi.getCurrentUser()).toEqual({
      id: 1,
      username: 'alice',
      realName: 'Alice',
      role: 'STAFF',
    });
  });

  it('401 response clears stored auth and redirects with encoded current path', async () => {
    localStorage.setItem('token', 'expired');
    localStorage.setItem('refreshToken', 'expired-refresh');
    localStorage.setItem('user', JSON.stringify({ id: 1, username: 'alice' }));
    deferredStateLoaded.add('alice');

    const locationMock = {
      pathname: '/requirements',
      search: '?status=开发中',
      href: 'http://localhost/requirements?status=%E5%BC%80%E5%8F%91%E4%B8%AD',
    };
    const originalLocation = window.location;
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: locationMock,
    });
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response(JSON.stringify({ code: 401, message: '未登录' }), {
          status: 401,
          headers: { 'Content-Type': 'application/json' },
        }),
      ),
    );

    try {
      await expect(superworkApi.getMyMenus()).rejects.toThrow('未登录');
      expect(localStorage.getItem('token')).toBeNull();
      expect(localStorage.getItem('user')).toBeNull();
      expect(deferredStateLoaded.size).toBe(0);
      expect(locationMock.href).toBe(
        `/user/login?redirect=${encodeURIComponent('/requirements?status=开发中')}`,
      );
    } finally {
      Object.defineProperty(window, 'location', {
        configurable: true,
        value: originalLocation,
      });
    }
  });

  it('hides layout chrome on /change-password route', () => {
    const route = routes.find((r) => r.path === '/change-password');
    expect(route).toBeDefined();
    expect(route?.layout).toBe(false);
  });
});
