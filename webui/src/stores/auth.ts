import { t } from '@/i18n';
/**
 * 鉴权状态。
 *
 * 存储管理员会话令牌、当前用户信息，并提供登录/登出/初始化方法。
 * 令牌持久化由 utils/http 负责（localStorage），store 只在内存中保留快照。
 */
import { defineStore } from 'pinia';
import { authApi } from '@/api';
import { ApiError, getStoredToken, setStoredToken } from '@/utils/http';
import type {
  AdminPermissions,
  AdminUser,
  LegalAgreementRef,
  LoginRequest,
  RegisterRequest,
} from '@/types/api';

interface AuthState {
  token: string | null;
  user: AdminUser | null;
  permissions: AdminPermissions | null;
  permissionsToken: string | null;
}

const USER_STORAGE_KEY = 'kp.adminUser';

function readStoredUser(): AdminUser | null {
  try {
    const raw = localStorage.getItem(USER_STORAGE_KEY) || sessionStorage.getItem(USER_STORAGE_KEY);
    return raw ? (JSON.parse(raw) as AdminUser) : null;
  } catch {
    return null;
  }
}

function writeStoredUser(user: AdminUser | null, remember = true) {
  if (user) {
    if (remember) {
      localStorage.setItem(USER_STORAGE_KEY, JSON.stringify(user));
      sessionStorage.removeItem(USER_STORAGE_KEY);
    } else {
      sessionStorage.setItem(USER_STORAGE_KEY, JSON.stringify(user));
      localStorage.removeItem(USER_STORAGE_KEY);
    }
  } else {
    localStorage.removeItem(USER_STORAGE_KEY);
    sessionStorage.removeItem(USER_STORAGE_KEY);
  }
}

export const useAuthStore = defineStore('auth', {
  state: (): AuthState => ({
    token: getStoredToken(),
    user: readStoredUser(),
    permissions: null,
    permissionsToken: null,
  }),

  getters: {
    isAuthenticated: (state) => Boolean(state.token),
    requirePasswordChange: (state) => Boolean(state.user?.firstLogin),
    isAdmin: (state) => state.user?.role === 'ADMIN',
    isRoot: (state) =>
      state.user?.role === 'ADMIN' &&
      Boolean(state.token) &&
      state.permissionsToken === state.token &&
      state.permissions?.root === true,
    /** Root has not yet agreed, for this deployment, to the licence, the third-party licences and the disclaimer. */
    legalConsentRequired: (state) =>
      state.user?.role === 'ADMIN' &&
      Boolean(state.token) &&
      state.permissionsToken === state.token &&
      state.permissions?.root === true &&
      state.permissions.legalConsentRequired === true,
    defaultRouteName: (state) => (state.user?.role === 'ADMIN' ? 'dashboard' : 'welcome'),
    displayName: (state) => state.user?.displayName || state.user?.username || t('账号'),
  },

  actions: {
    async login(payload: LoginRequest & { remember?: boolean }) {
      const { remember = true, ...loginPayload } = payload;
      const result = await authApi.login(loginPayload);
      this.token = result.accessToken;
      this.user = result.user;
      this.permissions = null;
      this.permissionsToken = null;
      setStoredToken(result.accessToken, remember);
      writeStoredUser(result.user, remember);
      return result;
    },

    async register(payload: RegisterRequest & { remember?: boolean }) {
      const { remember = true, ...registerPayload } = payload;
      const result = await authApi.register(registerPayload);
      this.token = result.accessToken;
      this.user = result.user;
      this.permissions = null;
      this.permissionsToken = null;
      setStoredToken(result.accessToken, remember);
      writeStoredUser(result.user, remember);
      return result;
    },

    async acceptLegalConsent(agreement: LegalAgreementRef) {
      const token = this.token;
      const permissions = await authApi.acceptLegalConsent(agreement);
      if (this.token === token) {
        this.permissions = permissions;
        this.permissionsToken = token;
      }
    },

    async loadPermissions(force = false) {
      const token = this.token;
      if (!token || !this.isAdmin) {
        this.permissions = null;
        this.permissionsToken = null;
        return;
      }
      if (!force && this.permissionsToken === token) return;
      try {
        const permissions = await authApi.permissions();
        if (this.token === token) {
          this.permissions = permissions;
          this.permissionsToken = token;
        }
      } catch (error) {
        if (this.token === token) {
          this.permissions = null;
          this.permissionsToken = null;
          if (error instanceof ApiError && error.status === 401) this.logout();
        }
        throw error;
      }
    },

    async refreshCurrentUser() {
      if (!this.token) return null;
      const user = await authApi.me();
      this.user = user;
      const remember = localStorage.getItem('kp.adminToken') !== null;
      writeStoredUser(user, remember);
      return user;
    },

    /**
     * 清空内存与持久化态。不主动跳转，由调用方决定路由行为。
     * 默认同时通知服务端作废该会话；令牌已被服务端判为失效（401）时传 `remote: false`。
     */
    logout(options: { remote?: boolean } = {}) {
      const token = this.token;
      if (token && options.remote !== false) {
        void authApi.logout(token).catch(() => undefined);
      }
      this.token = null;
      this.user = null;
      this.permissions = null;
      this.permissionsToken = null;
      setStoredToken(null);
      writeStoredUser(null);
    },
  },
});
