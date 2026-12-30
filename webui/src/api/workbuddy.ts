import { t } from '@/i18n';
import { pluginsApi } from '@/api/plugins';
import { ApiError } from '@/utils/http';

/**
 * WorkBuddy 插件（workbuddy）的面板协议，线格式见 .claude/worktrees/notes/workbuddy-contract.md 第 6 节：
 * 通过 POST /admin/plugin-modules/{pluginId}/rpc 调用插件在 settings.json 里声明的命令，入参和返回值都是 JSON 对象。
 * 预期内的失败（校验不通过、账号不存在、上游拒绝）不是 HTTP 错误，而是 `{ ok: false, code, message, field? }`，
 * 由调用方按 `field` 落到表单项上；HTTP 错误（插件没启动、命令不在白名单、插件抛异常）由全局拦截器提示。
 * 任何响应都不含令牌；这里也不记录、不缓存任何请求或响应的内容。
 */

/** 插件 id：面板的命令都发给它 */
export const WORKBUDDY_PLUGIN_ID = 'workbuddy';

/** 登录站点：国内站 / 官方国际站 / 旧桌面端国际版 */
export type WorkBuddySite = 'cn' | 'intl' | 'workbuddy';
export type WorkBuddyRealm = 'cn' | 'global';
/**
 * ok 正常；expiring 令牌快到期；reauth 刷新令牌也失效，需要重新登录；error 最近一次操作出错；
 * unregistered 插件库里有、宿主里没有对应账号
 */
export type WorkBuddyAccountStatus = 'ok' | 'expiring' | 'reauth' | 'error' | 'unregistered';
export type WorkBuddyLoginStatus = 'pending' | 'done' | 'failed' | 'expired' | 'cancelled';
export type WorkBuddyLogLevel = 'info' | 'warn' | 'error';
/** 预期内失败的分类 */
export type WorkBuddyFailureCode =
  | 'invalid'
  | 'not-found'
  | 'busy'
  | 'upstream'
  | 'host'
  | 'unsupported';

export interface WorkBuddySettings {
  autoSync: boolean;
  /** 15..10080 */
  syncIntervalMinutes: number;
  /** 5..1440 */
  refreshAheadMinutes: number;
  /** UUID 或空（空表示直连） */
  loginProxyChannelId: string;
  /**
   * 默认 false：向上游声明请求内容是私有的。true：允许上游把所有用户的请求内容用于模型优化（涉及隐私，只有管理员明确打开才发）
   */
  allowDataUse: boolean;
}

export interface WorkBuddyCredits {
  remaining: number;
  total: number;
  /** 这组数字是什么时候查到的 */
  checkedAt: string;
}

/** 插件库里的一个账号。时间都是 ISO-8601 字符串，没有则为空串 */
export interface WorkBuddyAccount {
  accountId: string;
  uid: string;
  nickname: string;
  site: WorkBuddySite;
  realm: WorkBuddyRealm;
  enterprise: boolean;
  status: WorkBuddyAccountStatus;
  statusNote: string;
  expiresAt: string;
  lastRefreshAt: string;
  lastUsedAt: string;
  credits: WorkBuddyCredits | null;
  /** 这个账号能用的模型数 */
  models: number;
  hostRegistered: boolean;
}

/** 一次浏览器登录。authUrl 只在 pending 时有 */
export interface WorkBuddyLogin {
  loginId: string;
  site: WorkBuddySite;
  status: WorkBuddyLoginStatus;
  authUrl: string;
  startedAt: string;
  expiresAt: string;
  message: string;
  accountId?: string;
}

export interface WorkBuddyPluginInfo {
  version: string;
  sdkVersion: string;
  /** 宿主有没有 WorkBuddy 需要的扩展点 */
  hostSupport: boolean;
  /** 插件有没有把自己登记到宿主 */
  registered: boolean;
  note: string;
  /**
   * 号池因上游限制了账号而暂停派发时才有：还要暂停多少秒（向上取整，至少 1）；没有暂停就没有这一项。
   * note 里同时有一句中文说明；早期版本的插件只有那句话，没有这一项
   */
  hold: { remainingSeconds: number } | null;
}

export interface WorkBuddyModelsInfo {
  count: number;
  enabled: number;
  /** 宿主里没有标价、需要管理员设价的上游模型 id；只列前面一部分（最多 50 个，状态太大时更少），总数看 unpricedCount */
  unpriced: string[];
  /** 没标价的模型总数；比 unpriced 列出的多时，多出来的没有列出 */
  unpricedCount: number;
  /** 上游已经不再提供的模型 id；同样只列一部分，总数看 offlineCount */
  offline: string[];
  offlineCount: number;
  lastSyncAt: string;
  lastSyncOk: boolean;
  lastSyncNote: string;
  /** 宿主的自定义模型目录还剩多少名额 */
  hostCatalogRoom: number;
}

export interface WorkBuddyActivity {
  at: string;
  level: WorkBuddyLogLevel;
  text: string;
}

export interface WorkBuddyState {
  plugin: WorkBuddyPluginInfo;
  vendor: { name: string; modelPrefix: string };
  settings: WorkBuddySettings;
  /** 状态放不下时只带前面一部分（最多 100 个）；这时 accountsTruncated 为 true，accountsTotal 是真正的总数 */
  accounts: WorkBuddyAccount[];
  accountsTruncated: boolean;
  accountsTotal: number;
  logins: WorkBuddyLogin[];
  models: WorkBuddyModelsInfo;
  /** 最近 50 条，新的在前 */
  activity: WorkBuddyActivity[];
}

export interface WorkBuddyImportResult {
  /** replaced：这次导入换掉了这个 uid 已有的凭证（更新），不是新增 */
  imported: Array<{ accountId: string; nickname: string; site: WorkBuddySite; replaced?: boolean }>;
  /** index 是这一项在粘贴内容里的位置，从 0 开始；reason 是插件写的中文原因 */
  skipped: Array<{ index: number; reason: string }>;
}

export interface WorkBuddySyncResult {
  added: number;
  existing: number;
  offline: number;
  note: string;
}

export interface RpcFailure {
  ok: false;
  code: WorkBuddyFailureCode | string;
  message: string;
  /** 出问题的字段，如 syncIntervalMinutes */
  field?: string;
}

export type RpcResult<T = unknown> = (T & { ok: true }) | RpcFailure;

export function isFailure<T>(result: RpcResult<T>): result is RpcFailure {
  return result.ok === false;
}

export interface WorkBuddyClient {
  /** silent：失败不弹全局提示（后台读取、探测插件在不在时用，失败由调用方自己处理） */
  panelState(options?: { silent?: boolean }): Promise<RpcResult<WorkBuddyState>>;
  loginStart(site: WorkBuddySite): Promise<RpcResult<{ login: WorkBuddyLogin }>>;
  loginCheck(loginId: string): Promise<RpcResult<{ login: WorkBuddyLogin }>>;
  loginCancel(loginId: string): Promise<RpcResult>;
  /** text 是粘贴的凭证 JSON；site 只在凭证里没写明站点时用 */
  accountImport(text: string, site?: WorkBuddySite): Promise<RpcResult<WorkBuddyImportResult>>;
  accountRefresh(accountId: string): Promise<RpcResult<{ account: WorkBuddyAccount }>>;
  accountCheck(accountId: string): Promise<RpcResult<{ account: WorkBuddyAccount }>>;
  /** keepHost：只删凭证，保留宿主里的账号 */
  accountRemove(accountId: string, keepHost?: boolean): Promise<RpcResult>;
  accountRegister(accountId: string): Promise<RpcResult<{ account: WorkBuddyAccount }>>;
  /** force：忽略「已提供」清单，把当前上游的全部模型重新登记（宿主里已有项的启停不变） */
  modelsSync(force?: boolean): Promise<RpcResult<WorkBuddySyncResult>>;
  settingsSave(settings: WorkBuddySettings): Promise<RpcResult<{ settings: WorkBuddySettings }>>;
}

/** 插件应当返回带 ok 的对象；其它内容（空、字符串、数组）当作协议错误，不让后面的代码去猜 */
function expectResult<T>(raw: unknown): RpcResult<T> {
  if (
    !raw ||
    typeof raw !== 'object' ||
    Array.isArray(raw) ||
    typeof (raw as RpcFailure).ok !== 'boolean'
  ) {
    throw new ApiError('PLUGIN_RPC_INVALID_RESPONSE', t('插件返回的内容无法识别'));
  }
  return raw as RpcResult<T>;
}

/** 绑定到某个插件 id 的客户端；每个方法对应契约里的一条命令 */
export function workbuddyClient(pluginId: string = WORKBUDDY_PLUGIN_ID): WorkBuddyClient {
  const call = async <T>(
    command: string,
    payload?: unknown,
    options?: { silent?: boolean },
  ): Promise<RpcResult<T>> =>
    expectResult<T>(await pluginsApi.moduleRpc<unknown>(pluginId, command, payload, options));
  return {
    panelState: (options) => call<WorkBuddyState>('panel.state', undefined, options),
    loginStart: (site) => call('login.start', { site }),
    loginCheck: (loginId) => call('login.check', { loginId }),
    loginCancel: (loginId) => call('login.cancel', { loginId }),
    accountImport: (text, site) => call('account.import', site ? { text, site } : { text }),
    accountRefresh: (accountId) => call('account.refresh', { accountId }),
    accountCheck: (accountId) => call('account.check', { accountId }),
    accountRemove: (accountId, keepHost = false) => call('account.remove', { accountId, keepHost }),
    accountRegister: (accountId) => call('account.register', { accountId }),
    modelsSync: (force = false) => call('models.sync', { force }),
    settingsSave: (settings) => call('settings.save', settings),
  };
}
