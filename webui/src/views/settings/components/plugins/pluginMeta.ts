/**
 * 插件开发页的文字与换算：把后端的状态、动作、结果、事件和错误代码翻成给人看的话，把审计行合并、分组。
 * 全是纯函数，由 tests/pluginConsole.test.mjs 对照后端的枚举检查有没有漏掉的代码。
 */
import { locale, t } from '@/i18n';
import { serverText } from '@/i18n/serverText';
import type { PluginAudit, PluginLog } from '@/api/plugins';

export type Tone = 'success' | 'warning' | 'danger' | 'info' | 'muted';
type Names = Record<string, () => string>;
export interface View {
  label: string;
  tone: Tone;
}

/** 表里没有的代码原样显示：后端比控制台新的时候，看到代码也好过看到空白 */
function named(names: Names, code: string): string {
  return Object.hasOwn(names, code) ? names[code]() : code;
}

/** 名称里有这段文字的代码：页面上显示的是名称，后端存的是代码，搜索时要一起找 */
function codesNamed(names: Names, text: string): string[] {
  const wanted = text.trim().toLowerCase();
  if (!wanted) return [];
  return Object.keys(names).filter((code) => names[code]().toLowerCase().includes(wanted));
}

/* ---------- 插件 ---------- */

const STATES: Record<string, { label: () => string; tone: Tone }> = {
  STOPPED: { label: () => t('已停止'), tone: 'muted' },
  STARTING: { label: () => t('启动中'), tone: 'info' },
  STARTED: { label: () => t('运行中'), tone: 'success' },
  STOPPING: { label: () => t('停止中'), tone: 'info' },
  FAILED: { label: () => t('失败'), tone: 'danger' },
  RESTART_REQUIRED: { label: () => t('需重启'), tone: 'danger' },
};

export function stateView(state: string): View {
  const known = STATES[state];
  return known ? { label: known.label(), tone: known.tone } : { label: state, tone: 'muted' };
}

const RESTARTS: Names = {
  INITIALIZATION_FAILED: () => t('构造或初始化失败，它自己创建的资源可能没有释放'),
  STOP_FAILED: () => t('停止代码抛出了异常'),
  RESOURCE_CLOSE_FAILED: () => t('有托管资源关闭失败'),
  RESOURCES_STILL_CLOSING: () => t('有托管资源还没有关闭完'),
  TASKS_STILL_RUNNING: () => t('有托管任务还没有退出'),
  REQUESTS_STILL_ACTIVE: () => t('有接口调用还没有结束'),
  UPSTREAM_CALLS_STILL_ACTIVE: () => t('有经过它的模型请求还没有结束'),
  CLEANUP_FAILED: () => t('清理时抛出了异常'),
  UNLOAD_FAILED: () => t('类加载器没能卸载'),
  OPERATION_TIMEOUT: () => t('操作超过 60 秒没有完成'),
  OPERATION_CANCELLED: () => t('操作中途被取消'),
};

/** 为什么要重启：后端的说明里有数量和异常名，但只有中文；别的语言按代码翻译 */
export function restartText(reason: { code: string; detail: string }): string {
  return locale.value === 'zh-CN' ? reason.detail : named(RESTARTS, reason.code);
}

const PROVIDES: Names = {
  UPSTREAM: () => t('模型上游'),
  PROMPT_INJECTION: () => t('提示词注入'),
  ASSISTANT: () => t('站内助手'),
  WIDGET: () => t('桌面挂件'),
  SETTINGS_PAGE: () => t('设置页'),
  PANEL_COMMANDS: () => t('面板命令'),
};

/** 运行中的插件给服务添了什么，影响大的在前 */
export function providedBy(provides: readonly string[] | undefined): string[] {
  const order = Object.keys(PROVIDES);
  const rank = (code: string) => (order.includes(code) ? order.indexOf(code) : order.length);
  return [...(provides ?? [])]
    .sort((a, b) => rank(a) - rank(b))
    .map((code) => named(PROVIDES, code));
}

/* ---------- 操作审计 ---------- */

/** 调用太多时后端把它们合在一起计数，这时插件、调用方、对象或地址写的是它 */
export const MANY = '*';

/** 一次调用是谁发起的，也就是审计里「来源」的三种 */
export const SOURCES = ['MANAGEMENT', 'PLUGIN', 'LEGACY'] as const;
export function sourceOf(row: PluginAudit): string {
  return row.source ?? 'LEGACY';
}

const ACTIONS: Names = {
  // 管理员对插件管理接口的调用
  VIEW_PLUGINS: () => t('查看插件列表'),
  SEND_CODE: () => t('发送验证码'),
  DEVELOPER_MODE_ON: () => t('开启开发者模式'),
  DEVELOPER_MODE_OFF: () => t('关闭开发者模式'),
  INSTALL: () => t('安装插件'),
  START: () => t('启动插件'),
  STOP: () => t('停止插件'),
  RELOAD: () => t('重载插件'),
  REMOVE: () => t('移除插件'),
  UNKNOWN: () => t('未知操作'),
  READ_CONFIG: () => t('读取配置'),
  CONFIGURE: () => t('修改配置'),
  DEBUG: () => t('执行调试命令'),
  VIEW_AUDIT: () => t('查看操作审计'),
  VIEW_LOGS: () => t('查看运行日志'),
  VIEW_SETTINGS: () => t('查看设置页'),
  SAVE_SETTINGS: () => t('保存设置页'),
  MODULE_RPC: () => t('调用面板命令'),
  // 插件对宿主接口的调用
  HTTP_REQUEST: () => t('调用服务接口'),
  HTTP_STREAM: () => t('调用服务接口（流式）'),
  EGRESS: () => t('访问外部服务'),
  SERVICE: () => t('取用内部服务'),
  REGISTER_UPSTREAM: () => t('注册模型上游'),
  UNREGISTER_UPSTREAM: () => t('撤销模型上游'),
  REGISTER_INJECTION: () => t('注册提示词注入'),
  UNREGISTER_INJECTION: () => t('撤销提示词注入'),
};
/** 审计改到接口层之前的记录用过的动作；和上面同名的（START、INSTALL……）含义相同 */
const LEGACY_ACTIONS: Names = {
  DEVELOPER_MODE: () => t('开发者模式'),
  CODE_REQUEST: () => t('验证申请'),
  CODE_DELIVERY: () => t('邮件发送'),
  PASSWORD_REJECTED: () => t('密码验证'),
  CHALLENGE_REJECTED: () => t('验证码验证'),
  VERIFICATION_REJECTED: () => t('双重验证'),
  RESTART_REQUIRED: () => t('重启诊断'),
};
export function actionLabel(action: string): string {
  return named(Object.hasOwn(ACTIONS, action) ? ACTIONS : LEGACY_ACTIONS, action);
}
/** 名称和关键字对得上的动作 */
export function actionCodes(text: string): string[] {
  return codesNamed({ ...ACTIONS, ...LEGACY_ACTIONS }, text);
}

const OUTCOMES: Record<string, { label: () => string; tone: Tone }> = {
  SUCCEEDED: { label: () => t('成功'), tone: 'success' },
  DENIED: { label: () => t('被拒绝'), tone: 'warning' },
  FAILED: { label: () => t('失败'), tone: 'danger' },
  TIMEOUT: { label: () => t('已超时'), tone: 'danger' },
  CANCELLED: { label: () => t('已取消'), tone: 'muted' },
  REQUESTED: { label: () => t('没有结果'), tone: 'warning' },
};
const LEGACY_OUTCOMES: Names = {
  ENABLED: () => t('已开启'),
  DISABLED: () => t('已停用'),
  ACCEPTED: () => t('已受理'),
  SENT: () => t('已发送'),
  OPERATION_TIMEOUT: () => t('已超时'),
  OPERATION_CANCELLED: () => t('已取消'),
};
export function outcomeView(row: PluginAudit): View {
  // 旧记录的操作前后各有一行，写「没有结果」会误导
  if (row.outcome === 'REQUESTED' && sourceOf(row) === 'LEGACY') {
    return { label: t('已发起'), tone: 'muted' };
  }
  if (row.running) return { label: t('执行中'), tone: 'info' };
  // 旧的「重启诊断」把原因代码写在结果里，页面把它显示在状态码的位置（answerCode）
  if (isLegacyDiagnosis(row)) return { label: t('需重启'), tone: 'danger' };
  const known = OUTCOMES[row.outcome];
  if (known) return { label: known.label(), tone: known.tone };
  return { label: named(LEGACY_OUTCOMES, row.outcome), tone: 'muted' };
}

function isLegacyDiagnosis(row: PluginAudit): boolean {
  return sourceOf(row) === 'LEGACY' && row.action === 'RESTART_REQUIRED';
}

/** 接口回了什么：状态码；没有状态码（没等到回答、不是 HTTP 接口）时是错误代码 */
export function answerCode(row: PluginAudit): string {
  if (row.status) return String(row.status);
  return row.errorCode || (isLegacyDiagnosis(row) ? row.outcome : '');
}

/** 结果筛选：一个选项可以对应后端的几种结果 */
export const OUTCOME_FILTERS: ReadonlyArray<{ value: string; label: () => string }> = [
  { value: 'SUCCEEDED', label: () => t('成功') },
  { value: 'DENIED', label: () => t('被拒绝') },
  { value: 'FAILED,TIMEOUT', label: () => t('失败') },
  { value: 'CANCELLED', label: () => t('已取消') },
  { value: 'REQUESTED', label: () => t('没有结果') },
];

const CODES: Names = {
  PLUGIN_ROOT_REQUIRED: () => t('只有初始 Root 管理员可以管理插件'),
  FIRST_LOGIN_PASSWORD_CHANGE_REQUIRED: () => t('调用方还没有修改初始密码'),
  ADMIN_ROLE_REQUIRED: () => t('调用方不是管理员'),
  PLUGIN_DEVELOPER_MODE_REQUIRED: () => t('开发者模式没有开启'),
  PLUGIN_VERIFICATION_FAILED: () => t('密码或验证码不对，或验证已过期'),
  PLUGIN_VERIFICATION_LOCKED: () => t('连续失败太多次，验证暂时锁定'),
  PLUGIN_CODE_COOLDOWN: () => t('验证码发送得太频繁'),
  PLUGIN_ROOT_EMAIL_MISSING: () => t('Root 没有绑定邮箱'),
  PLUGIN_RISK_ACCEPTANCE_REQUIRED: () => t('没有同意插件协议'),
  PLUGIN_AGREEMENT_CHANGED: () => t('同意的不是当前版本的协议'),
  PLUGIN_OPERATION_FAILED: () => t('插件的代码抛出了异常，堆栈在运行日志里'),
  PLUGIN_HOST_FAILED: () => t('宿主自己出了错，和插件无关，堆栈在运行日志里'),
  PLUGIN_OPERATION_TIMEOUT: () => t('超过 60 秒没有完成'),
  PLUGIN_BUSY: () => t('前面的插件操作一直没有结束，没轮到它，什么也没有执行'),
  PLUGIN_COMMAND_UNSUPPORTED: () => t('插件没有实现这个命令'),
  PLUGIN_RESTART_REQUIRED: () => t('插件没有清理干净，重启服务后才能再启动'),
  PLUGIN_SETTINGS_INVALID: () => t('设置里有未声明的字段，或值的类型不对'),
  PLUGIN_SETTINGS_UNAVAILABLE: () => t('插件没有运行，或没有设置页'),
  PLUGIN_RPC_FORBIDDEN: () => t('插件没有声明这个命令'),
  PLUGIN_RPC_BUSY: () => t('同时执行的面板命令太多'),
  PLUGIN_AUDIT_UNAVAILABLE: () => t('审计写不进数据库，操作没有执行'),
  PLUGIN_TOO_MANY_CHANGES: () => t('一分钟内的修改太多'),
  INVALID_PLUGIN: () => t('插件包或参数不符合要求'),
  INVALID_FILTER: () => t('没有这样的筛选条件'),
  VALIDATION_ERROR: () => t('请求的参数不符合要求'),
  PAYLOAD_TOO_LARGE: () => t('上传内容过大'),
  REQUEST_INCOMPLETE: () => t('请求没有传完连接就断开了，什么也没有执行'),
  INTERNAL_ERROR: () => t('服务内部错误，详见服务端日志'),
  // 插件对宿主接口的调用
  PLUGIN_REVOKED: () => t('插件已经停止，不能再调用'),
  DEVELOPER_MODE_DISABLED: () => t('开发者模式已经关闭'),
  ROOT_UNAVAILABLE: () => t('Root 账号被停用或不存在'),
  INVALID_REQUEST: () => t('参数不符合接口的约定'),
  CONFLICT: () => t('厂商或模型前缀已被另一个插件占用'),
  TIMEOUT: () => t('等待回答超时'),
  NO_ANSWER: () => t('请求可能已经发出，但没有收到回答'),
  NOT_SENT: () => t('请求没有发出去'),
};
/** 错误代码的含义；不认识的返回空串，只显示代码 */
export function codeMeaning(code: string | undefined): string {
  return code && Object.hasOwn(CODES, code) ? CODES[code]() : '';
}

const DETAILS: Names = {
  command: () => t('命令'),
  file: () => t('上传的文件'),
  version: () => t('插件版本'),
  replaces: () => t('替换的版本'),
  sha256: () => 'SHA-256',
  changed: () => t('改动的字段'),
  answer: () => t('插件的回答'),
  verified: () => t('通过的验证'),
  agreement: () => t('同意的协议'),
  rejected: () => t('没通过的验证'),
  attempt: () => t('连续第几次'),
  developer_mode: () => t('开发者模式'),
  not_stopped: () => t('没有停掉的插件'),
  exception: () => t('异常类型'),
  route: () => t('出站线路'),
  model_prefix: () => t('模型前缀'),
};
const DETAIL_VALUES: Record<string, Names> = {
  route: {
    direct: () => t('服务器直连'),
    account: () => t('账号绑定的线路'),
    channel: () => t('指定的代理节点'),
  },
  changed: { nothing: () => t('没有改动') },
  answer: { 'ok=false': () => t('没有执行成功（ok=false）') },
  developer_mode: { off: () => t('已停用') },
  rejected: {
    challenge: () => t('验证码无效或已过期'),
    'password-or-code': () => t('密码或验证码不对'),
  },
};

export interface DetailPair {
  name: string;
  label: string;
  value: string;
}

/** 审计的 detail 是 `名称=值` 的列表，带空格的值加引号；不是这种写法的（旧记录）整句放在 text 里 */
export function detailOf(row: PluginAudit): { pairs: DetailPair[]; text: string } {
  const detail = (row.detail ?? '').trim();
  if (!detail || sourceOf(row) === 'LEGACY') return { pairs: [], text: detail };
  const pairs: DetailPair[] = [];
  const pattern = /([A-Za-z][\w.-]*)=(?:"((?:[^"\\]|\\.)*)"|([^\s"]*))(?:\s+|$)/y;
  while (pattern.lastIndex < detail.length) {
    const match = pattern.exec(detail);
    if (!match) return { pairs: [], text: detail };
    const [, name, quoted, plain] = match;
    const value = quoted === undefined ? plain : quoted.replace(/\\(.)/g, '$1');
    pairs.push({
      name,
      label: named(DETAILS, name),
      value: named(DETAIL_VALUES[name] ?? {}, value),
    });
  }
  return { pairs, text: '' };
}

/** 一行审计里除了接口之外最值得直接看到的那一点：哪个命令、哪个文件、改了什么 */
export function detailHighlight(row: PluginAudit): string {
  const { pairs } = detailOf(row);
  const value = (name: string) => pairs.find((pair) => pair.name === name)?.value ?? '';
  const parts = ['command', 'file', 'changed', 'answer', 'rejected', 'version', 'route'].map(value);
  // 单独一串插件名看不出是什么意思
  if (value('not_stopped')) parts.push(t('没停掉：{p0}', { p0: value('not_stopped') }));
  return parts.filter(Boolean).join(' · ');
}

/** 路由里的路径部分：`PUT /admin/accounts/{accountId}` → `/admin/accounts/{accountId}` */
function routePath(operation: string): string {
  const space = operation.indexOf(' ');
  return space < 0 ? '' : operation.slice(space + 1);
}

/** 类名只留最后一段；别的原样 */
export function shortType(name: string): string {
  return /^[\w$]+(\.[\w$]+)+$/.test(name) ? name.slice(name.lastIndexOf('.') + 1) : name;
}

/**
 * 调用的对象，写在动作后面：管理接口是哪个插件，插件的调用是哪个路径、主机、服务。和接口本身重复的不再写一遍。
 * full 是悬停时看的全名。
 */
export function objectOf(row: PluginAudit): { text: string; full: string } {
  if (sourceOf(row) !== 'PLUGIN') {
    if (row.pluginId !== MANY) return { text: row.pluginId, full: row.pluginId };
    // 新记录里表示短时间内涉及的插件太多，合在了一起；旧记录里表示和哪个插件都无关
    return { text: sourceOf(row) === 'LEGACY' ? '' : t('多个插件'), full: '' };
  }
  const target = row.target ?? '';
  if (!target || target === routePath(row.operation ?? '')) return { text: '', full: '' };
  if (target === MANY) return { text: t('多个对象'), full: '' };
  if (row.action === 'SERVICE' || row.action.endsWith('_INJECTION')) {
    return { text: shortType(target), full: target };
  }
  return { text: target, full: target };
}

/** 谁调用的：插件，或某个管理员。旧记录没有存名字，names 是已知的 id → 名字，也查不到时写 id */
export function callerOf(
  row: PluginAudit,
  names: ReadonlyMap<string, string> = new Map(),
): { name: string; plugin: boolean; full: string } {
  if (!row.actor || row.actor === 'system') return { name: t('系统'), plugin: false, full: '' };
  if (row.actor === MANY) return { name: t('多个调用方'), plugin: false, full: '' };
  const plugin = row.actor.startsWith('plugin:');
  const id = plugin ? row.actor.slice('plugin:'.length) : row.actor;
  return { name: row.actorName || names.get(row.actor) || id, plugin, full: row.actor };
}

/** 调用方的网络地址；插件的调用没有 */
export function addressOf(row: PluginAudit): string {
  return row.clientAddress === MANY ? t('多个地址') : (row.clientAddress ?? '');
}

export interface AuditFilter {
  plugin: string;
  source: string;
  /** 一种或几种结果，用逗号隔开 */
  outcome: string;
  q: string;
}

/** 后端已经筛过；在页面上再比一次，换条件时已有的行立刻变，不用等下一次读取。关键字只有后端会找 */
export function matchesAudit(row: PluginAudit, filter: AuditFilter): boolean {
  if (filter.plugin && row.pluginId !== filter.plugin) return false;
  if (filter.source && sourceOf(row) !== filter.source) return false;
  return !filter.outcome || filter.outcome.split(',').includes(row.outcome);
}

/**
 * 用重新读到的最新一页更新列表。这一页的编号范围以它为准（执行前写的那条，有了结果后端就不再给），更早的留着；
 * 新的太多、和已有的接不上时只留新的，joined 为 false。
 */
export function renewRows(
  known: readonly PluginAudit[],
  found: readonly PluginAudit[],
  full: boolean,
): { rows: PluginAudit[]; joined: boolean } {
  const oldest = found.at(-1)?.id ?? 0;
  if (!full || !known.some((row) => row.id >= oldest)) return { rows: [...found], joined: false };
  const ended = new Set(found.map((row) => (row.outcome === 'REQUESTED' ? null : row.callId)));
  const older = known.filter(
    (row) => row.id < oldest && !(row.outcome === 'REQUESTED' && row.callId && ended.has(row.callId)),
  );
  return { rows: [...found, ...older], joined: true };
}

/** 页面上的一行：一条记录，或连着的若干条一样的记录 */
export interface AuditLine {
  /** 重读之后还是同一行：等到了结果，或上面又合进来几条时，展开着的不收起 */
  key: string | number;
  row: PluginAudit;
  rows: PluginAudit[];
  calls: number;
  firstAt: string;
  lastAt: string;
  durationMs: number;
  maxDurationMs: number;
}

/** 有编号的是单独记下的一次操作，两次启动就是两行；面板命令例外，面板可能连着发好多次 */
const isCounted = (row: PluginAudit) => !row.callId || row.action === 'MODULE_RPC';

function sameCall(a: PluginAudit, b: PluginAudit): boolean {
  return (
    sourceOf(a) !== 'LEGACY' &&
    a.outcome !== 'REQUESTED' &&
    isCounted(a) &&
    isCounted(b) &&
    sourceOf(a) === sourceOf(b) &&
    a.action === b.action &&
    a.pluginId === b.pluginId &&
    a.actor === b.actor &&
    a.clientAddress === b.clientAddress &&
    a.operation === b.operation &&
    a.target === b.target &&
    a.outcome === b.outcome &&
    (a.status ?? null) === (b.status ?? null) &&
    a.errorCode === b.errorCode &&
    a.detail === b.detail &&
    dayOf(a.at) === dayOf(b.at)
  );
}

/**
 * 记录变成页面上的行，新的在前。插件的调用按时间窗合并计数，窗口结束才写进数据库，编号比时间晚，所以这里按时间排。
 * 连着的、除时间外都一样的记录（插件面板每隔几秒调一次同一个命令）合成一行，次数相加。
 */
export function auditLines(rows: readonly PluginAudit[]): AuditLine[] {
  const lines: AuditLine[] = [];
  const recent = [...rows].sort((a, b) => Date.parse(b.at) - Date.parse(a.at) || b.id - a.id);
  const taken = new Set<string>();
  for (const row of recent) {
    // 执行前后各写一次，编号不同，调用编号相同；一次调用极少数时候会有两个结果，那是两行
    const key = row.callId && !taken.has(row.callId) ? row.callId : row.id;
    if (row.callId) taken.add(row.callId);
    const calls = row.calls ?? 1;
    const durationMs = row.durationMs ?? 0;
    const maxDurationMs = row.maxDurationMs ?? durationMs;
    const firstAt = row.firstAt || row.at;
    const last = lines.at(-1);
    if (last && sameCall(last.row, row)) {
      last.key = key;
      last.rows.push(row);
      last.calls += calls;
      last.durationMs += durationMs;
      last.maxDurationMs = Math.max(last.maxDurationMs, maxDurationMs);
      if (Date.parse(firstAt) < Date.parse(last.firstAt)) last.firstAt = firstAt;
      continue;
    }
    lines.push({
      key,
      row,
      rows: [row],
      calls,
      firstAt,
      lastAt: row.at,
      durationMs,
      maxDurationMs,
    });
  }
  return lines;
}

export interface AuditDay {
  day: string;
  label: string;
  lines: AuditLine[];
}

/** 按本地日期分组，新的在前 */
export function auditDays(lines: readonly AuditLine[], now = new Date()): AuditDay[] {
  const days: AuditDay[] = [];
  for (const line of lines) {
    const day = dayOf(line.lastAt);
    const last = days.at(-1);
    if (last?.day === day) last.lines.push(line);
    else days.push({ day, label: dayLabel(line.lastAt, now), lines: [line] });
  }
  return days;
}

/* ---------- 运行日志 ---------- */

export const LEVELS = ['DEBUG', 'INFO', 'WARN', 'ERROR'] as const;
export const LOG_SOURCES = ['HOST', 'API', 'PLUGIN'] as const;

const LOG_SOURCE_NAMES: Names = {
  HOST: () => t('宿主'),
  API: () => t('接口'),
  PLUGIN: () => t('插件'),
};
export function logSourceLabel(source: string): string {
  return named(LOG_SOURCE_NAMES, source);
}

/** 宿主写的事件。插件自己的事件由插件命名，原样显示代码 */
const EVENTS: Names = {
  INSTALLED: () => t('已安装'),
  STARTED: () => t('已启动'),
  STOPPED: () => t('已停止'),
  REMOVED: () => t('已移除'),
  CONFIGURED: () => t('配置已修改'),
  INSTALL_FAILED: () => t('安装失败'),
  START_FAILED: () => t('启动失败'),
  STOP_FAILED: () => t('停止失败'),
  RELOAD_FAILED: () => t('重载失败'),
  REMOVE_FAILED: () => t('移除失败'),
  STARTUP_FAILED: () => t('随服务启动失败'),
  STARTUP_SKIPPED: () => t('没有随服务启动插件'),
  STOP_CALLBACK_FAILED: () => t('插件的停止代码出错'),
  CLEANUP_FAILED: () => t('清理失败'),
  UNLOAD_FAILED: () => t('卸载失败'),
  DEBUG_FAILED: () => t('调试命令出错'),
  MODULE_RPC_FAILED: () => t('面板命令出错'),
  SETTINGS_INVALID: () => t('settings.json 无效'),
  WIDGET_INVALID: () => t('widget.json 无效'),
  OPERATION_TIMEOUT: () => t('操作超时'),
  OPERATION_CANCELLED: () => t('操作被取消'),
  RESTART_REQUIRED: () => t('需要重启服务'),
  RESOURCE_CLOSE_FAILED: () => t('资源关闭失败'),
  INJECTION_REVOKE_FAILED: () => t('提示词注入撤销失败'),
  UPSTREAM_DRAIN_FAILED: () => t('模型上游收尾失败'),
  UPSTREAM_REVOKE_FAILED: () => t('模型上游撤销失败'),
  PLUGIN_STATE_WRITE_FAILED: () => t('插件状态写入失败'),
  SHUTDOWN_CLEANUP_INCOMPLETE: () => t('服务关闭时没有清理完'),
  AUDIT_WRITE_FAILED: () => t('审计写入失败'),
  AUDIT_BUFFER_FULL: () => t('审计暂存已满，多出的调用合并计数'),
  AUDIT_CALLS_DROPPED: () => t('有调用没能记进审计'),
  AUDIT_PRUNE_FAILED: () => t('过期审计清理失败'),
  TASK_SCHEDULED: () => t('任务已登记'),
  TASK_CANCELLED: () => t('任务已取消'),
  TASK_FAILED: () => t('任务出错'),
};
/** 名称和关键字对得上的事件；接口调用的事件就是审计里的动作 */
export function eventCodes(text: string): string[] {
  return [...new Set([...codesNamed(EVENTS, text), ...codesNamed(ACTIONS, text)])];
}
/** 名称和关键字对得上的结果，用来找接口调用；成功的调用在页面上不写「成功」，也就不找 */
export function outcomeCodes(text: string): string[] {
  return codesNamed(outcomeNames(), text).filter((code) => code !== 'SUCCEEDED');
}

/** 一条日志按来源整理成同一个样子：标题（事件或接口）、说明，和剩下的字段 */
export interface LogLine {
  /** 等宽显示的代码：事件，或接口 */
  code: string;
  /** 事件的中文名，没有时为空 */
  title: string;
  message: string;
  fields: Array<[string, string]>;
}

/** 接口调用已经写在标题和说明里的字段 */
const CALL_FIELDS = ['operation', 'target', 'outcome', 'status', 'code', 'duration_ms'];

export function logLine(entry: PluginLog): LogLine {
  const fields = Object.entries(entry.fields ?? {});
  const event = entry.event ?? 'MESSAGE';
  if (entry.source === 'API') {
    const value = (name: string) => entry.fields?.[name] ?? '';
    const operation = value('operation');
    const target = value('target');
    const outcome = value('outcome');
    const answer = [
      outcome && outcome !== 'SUCCEEDED' ? named(outcomeNames(), outcome) : '',
      value('status'),
      value('code'),
      value('duration_ms') ? formatDuration(Number(value('duration_ms'))) : '',
    ];
    const shown = event === 'SERVICE' || event.endsWith('_INJECTION') ? shortType(target) : target;
    return {
      code: operation || event,
      title: actionLabel(event),
      message: [target === routePath(operation) ? '' : shown, ...answer, entry.message]
        .filter(Boolean)
        .join(' · '),
      fields: fields.filter(([name]) => !CALL_FIELDS.includes(name)),
    };
  }
  return {
    code: event === 'MESSAGE' ? '' : event,
    title: entry.source === 'HOST' && Object.hasOwn(EVENTS, event) ? EVENTS[event]() : '',
    message: entry.source === 'HOST' ? hostText(entry) : entry.message,
    fields,
  };
}

/** 宿主写的说明是中文；插件自己写的不翻译 */
function hostText(entry: PluginLog): string {
  const code = entry.fields?.code;
  return entry.event === 'RESTART_REQUIRED' && code
    ? restartText({ code, detail: entry.message })
    : serverText(entry.message);
}

function outcomeNames(): Names {
  return Object.fromEntries(Object.entries(OUTCOMES).map(([code, view]) => [code, view.label]));
}

export interface LogFilter {
  plugin: string;
  level: string;
  source: string;
  q: string;
}

/**
 * 和后端同样的筛选，在页面上再做一次：换筛选条件时已有的行立刻变，不用等下一次读取；后端不认识某个条件时结果也对。
 */
export function matchesLog(entry: PluginLog, filter: LogFilter): boolean {
  if (filter.plugin && entry.pluginId !== filter.plugin) return false;
  if (filter.source && (entry.source ?? 'PLUGIN') !== filter.source) return false;
  if (filter.level) {
    const levels: readonly string[] = LEVELS;
    if (levels.indexOf(entry.level) < levels.indexOf(filter.level)) return false;
  }
  const text = filter.q.trim().toLowerCase();
  if (!text) return true;
  const { title, message } = logLine(entry);
  return [
    title,
    message,
    entry.message,
    entry.event ?? '',
    entry.pluginId,
    ...Object.entries(entry.fields ?? {}).map(([name, value]) => `${name}=${value}`),
    entry.error?.type ?? '',
    ...(entry.error?.causes ?? []),
    ...(entry.error?.frames ?? []),
  ].some((part) => part.toLowerCase().includes(text));
}

/* ---------- 时间与数量 ---------- */

const pad = (value: number, length = 2) => String(value).padStart(length, '0');

function dayOf(value: string): string {
  const at = new Date(value);
  return Number.isNaN(at.getTime())
    ? ''
    : `${at.getFullYear()}-${pad(at.getMonth() + 1)}-${pad(at.getDate())}`;
}

export function dayLabel(value: string, now = new Date()): string {
  const day = dayOf(value);
  if (!day) return '—';
  if (day === dayOf(now.toISOString())) return t('今天');
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  if (day === dayOf(yesterday.toISOString())) return t('昨天');
  const at = new Date(value);
  return at.toLocaleDateString(locale.value, {
    month: 'short',
    day: 'numeric',
    weekday: 'short',
    ...(at.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }),
  });
}

/** 一天之内的时刻；运行日志要看到毫秒 */
export function clock(value: string, millis = false): string {
  const at = new Date(value);
  if (Number.isNaN(at.getTime())) return '—';
  const text = `${pad(at.getHours())}:${pad(at.getMinutes())}:${pad(at.getSeconds())}`;
  return millis ? `${text}.${pad(at.getMilliseconds(), 3)}` : text;
}

export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) return '—';
  if (ms < 1) return '< 1 ms';
  if (ms < 999.5) return `${Math.round(ms)} ms`;
  if (ms < 9_950) return `${(ms / 1000).toFixed(1)} s`;
  const seconds = Math.round(ms / 1000);
  if (seconds < 60) return `${seconds} s`;
  return seconds % 60 ? `${Math.floor(seconds / 60)} min ${seconds % 60} s` : `${seconds / 60} min`;
}

export function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const kib = Math.round(bytes / 1024);
  return kib < 1024 ? `${kib} KiB` : `${(bytes / 1024 / 1024).toFixed(1)} MiB`;
}
