import { t } from '@/i18n';
import http, { ApiError, unwrap } from '@/utils/http';
import type { ApiResponse } from '@/types/api';

export interface PluginInfo {
  id: string;
  version: string;
  provider: string;
  description: string;
  sha256: string;
  size: number;
  autoStart: boolean;
  state: string;
  /** 失败的原因，没有失败时为空 */
  error: string;
  installedAt: string;
  /** 正在运行的插件是什么时候启动的，没在运行时为 null */
  startedAt?: string | null;
  /** 正在运行的插件给服务添了什么：SETTINGS_PAGE、PANEL_COMMANDS、WIDGET、ASSISTANT、UPSTREAM、PROMPT_INJECTION */
  provides?: string[];
}
export interface PluginRestartReason {
  pluginId: string;
  operation: string;
  code: string;
  detail: string;
  at: string;
}
export interface PluginStatus {
  root: boolean;
  developerMode: boolean;
  runtimeDisabled: boolean;
  restartRequired: boolean;
  rootEmail: string;
  apiVersion: string;
  plugins: PluginInfo[];
  restartReasons: PluginRestartReason[];
  sdkVersion?: string;
}
/** 一条运行日志：谁写的（source）、发生了什么（event）、给人看的话（message）、字段和至多一个异常 */
export interface PluginLog {
  sequence: number;
  at: string;
  pluginId: string;
  level: string;
  message: string;
  /** HOST 宿主对插件做的事，API 插件对宿主接口的调用，PLUGIN 插件自己写的 */
  source?: string;
  /** 大写的事件代码；MESSAGE 表示一行普通文字 */
  event?: string;
  fields?: Record<string, string>;
  error?: PluginLogError;
}
export interface PluginLogError {
  type: string;
  causes: string[];
  frames: string[];
}
export interface PluginLogQuery {
  plugin?: string;
  /** 已有的最后一条的 sequence：从紧跟着它的一条取起；不给就取最新的 */
  after?: number;
  /** 已有的最早一条的 sequence：取它之前最近的 */
  before?: number;
  /** 最低级别 */
  level?: string;
  source?: string;
  q?: string;
  /** 事件代码，用逗号隔开：文字里没有 q 的，事件在这里面也算找到 */
  event?: string;
  /** 结果代码，用逗号隔开，对接口调用起同样的作用 */
  outcome?: string;
  limit?: number;
}
/** 一次 API 调用，或合并计数的若干次相同的调用。升级前的旧记录 source 为 LEGACY，没有后面这些字段 */
export interface PluginAudit {
  id: number;
  at: string;
  pluginId: string;
  actor: string;
  action: string;
  outcome: string;
  detail: string;
  /** MANAGEMENT 管理员对插件管理接口的调用，PLUGIN 插件对宿主接口的调用，LEGACY 升级前的记录 */
  source?: string;
  callId?: string | null;
  actorName?: string;
  clientAddress?: string;
  /** 被调用的接口：HTTP 路由或 SDK 方法 */
  operation?: string;
  /** 调用的对象：不带查询串的路径、主机、服务类型；* 表示很多个 */
  target?: string;
  status?: number | null;
  errorCode?: string;
  /** 这一行代表多少次调用，从 firstAt 到 at */
  calls?: number;
  durationMs?: number;
  maxDurationMs?: number;
  firstAt?: string | null;
  /** 只有还没有结果的（REQUESTED）才有：是还在执行，还是执行中服务停了 */
  running?: boolean;
}
export interface PluginAuditQuery {
  plugin?: string;
  /** 只取 id 比它小的，0 为第一页 */
  before?: number;
  source?: string;
  /** 一个或多个结果，用逗号隔开 */
  outcome?: string;
  q?: string;
  /** 动作代码，用逗号隔开：文字里没有 q 的，动作在这里面也算找到 */
  action?: string;
  limit?: number;
}
export interface PluginApiUsage {
  calls: number;
  denied: number;
  failed: number;
}
export interface PluginAuditSummary {
  since: string;
  management: PluginApiUsage;
  plugin: PluginApiUsage;
  plugins: Array<PluginApiUsage & { pluginId: string }>;
}
export interface PluginChallenge {
  id: string;
  email: string;
  expiresAt: string;
  resendAfterSeconds: number;
}
export interface PluginSettingPage {
  pluginId: string;
  title: string;
  group: string;
}
export interface PluginSettingField {
  key: string;
  type: string;
  label: string;
  min?: number;
  max?: number;
  step?: number;
  rows?: number;
  default?: unknown;
  /** Fixed choices for `select` fields. */
  options?: string[];
}
export interface PluginModuleSettings {
  pluginId: string;
  title: string;
  hint: string;
  fields: PluginSettingField[];
  config: Record<string, unknown>;
  models: Array<{ id: string; name: string; provider: string }>;
  /** Name of a panel bundled with the console that replaces the generic form; absent for plain forms. */
  view?: string;
}

interface Quiet {
  /** 失败时不弹全局提示，由调用方显示 */
  silent?: boolean;
}

const base = '/admin/plugins';
/** 插件操作一个接一个做：后端最多等 60 秒轮到它，再给它 60 秒 */
const OPERATION_MS = 130_000;
export const pluginsApi = {
  status: (options: Quiet = {}) =>
    unwrap<PluginStatus>(http.get(`${base}`, { silent: options.silent === true })),
  /** 失败显示在对话框里，不弹全局提示；下面的 enable 也是 */
  sendCode: (password: string) =>
    unwrap<PluginChallenge>(http.post(`${base}/verification`, { password }, { silent: true })),
  /** 开启开发者模式：Root 密码、邮箱验证码，以及同意的《插件许可与使用协议》（读到的版本、语言和 SHA-256） */
  enable: (payload: {
    password: string;
    challengeId: string;
    code: string;
    acceptRisk: boolean;
    agreementVersion: string;
    agreementLocale: string;
    agreementSha256: string;
  }) => unwrap<boolean>(http.post(`${base}/developer-mode`, payload, { silent: true })),
  disable: () => unwrap<boolean>(http.delete(`${base}/developer-mode`, { timeout: OPERATION_MS })),
  upload(file: File) {
    const body = new FormData();
    body.append('file', file);
    return unwrap<boolean>(http.post(base, body, { timeout: OPERATION_MS }));
  },
  action: (id: string, action: string) =>
    unwrap<boolean>(
      http.post(`${base}/${encodeURIComponent(id)}/actions/${action}`, {}, { timeout: OPERATION_MS }),
    ),
  config: (id: string) => unwrap<string>(http.get(`${base}/${encodeURIComponent(id)}/config`)),
  configure: (id: string, json: string) =>
    unwrap<boolean>(
      http.put(`${base}/${encodeURIComponent(id)}/config`, { json }, { timeout: OPERATION_MS }),
    ),
  /** 失败显示在调试窗口里，不弹全局提示 */
  debug: (id: string, command: string, json: string) =>
    unwrap<{ json: string; durationMs: number }>(
      http.post(
        `${base}/${encodeURIComponent(id)}/debug`,
        { command, json },
        { timeout: OPERATION_MS, silent: true },
      ),
    ),
  logs: (query: PluginLogQuery = {}, options: Quiet = {}) =>
    unwrap<PluginLog[]>(
      http.get<ApiResponse<PluginLog[]>>(`${base}/logs`, {
        params: query,
        silent: options.silent === true,
      }),
    ),
  audit: (query: PluginAuditQuery = {}, options: Quiet = {}) =>
    unwrap<PluginAudit[]>(
      http.get(`${base}/audit`, { params: query, silent: options.silent === true }),
    ),
  /** 最近若干小时的调用次数；只是附加信息，失败时不弹提示 */
  auditSummary: (hours = 24) =>
    unwrap<PluginAuditSummary>(
      http.get(`${base}/audit/summary`, { params: { hours }, silent: true }),
    ),
  settingPages: () => unwrap<PluginSettingPage[]>(http.get('/system/plugin-settings')),
  moduleSettings: (id: string) =>
    unwrap<PluginModuleSettings>(
      http.get(`/admin/plugin-modules/${encodeURIComponent(id)}/settings`),
    ),
  saveModuleSettings: (id: string, config: Record<string, unknown>) =>
    unwrap<PluginModuleSettings>(
      http.put(`/admin/plugin-modules/${encodeURIComponent(id)}/settings`, config, {
        timeout: OPERATION_MS,
      }),
    ),
  /**
   * 调用插件设置页声明过的 RPC 命令（settings.json 的 rpc.read / rpc.write）。入参和返回值都是 JSON 对象，
   * 线上是字符串；插件预期内的失败写在返回值里（ok:false），不会变成 HTTP 错误。
   */
  moduleRpc: async <T = unknown>(
    id: string,
    command: string,
    payload: unknown = {},
    options: { silent?: boolean } = {},
  ): Promise<T> => {
    const result = await unwrap<{ json: string; durationMs: number }>(
      http.post(
        `/admin/plugin-modules/${encodeURIComponent(id)}/rpc`,
        { command, json: JSON.stringify(payload ?? {}) },
        { timeout: OPERATION_MS, silent: options.silent === true },
      ),
    );
    try {
      return JSON.parse(result.json) as T;
    } catch {
      throw new ApiError('PLUGIN_RPC_INVALID_JSON', t('插件返回的内容不是有效的 JSON'));
    }
  },
};
