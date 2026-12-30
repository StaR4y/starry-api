import { locale, t } from '@/i18n';
import { formatDateTime } from '@/utils/format';
import { webLink } from '@/utils/webLink';
import type {
  RpcFailure,
  WorkBuddyAccount,
  WorkBuddyAccountStatus,
  WorkBuddyActivity,
  WorkBuddyCredits,
  WorkBuddyImportResult,
  WorkBuddyLogin,
  WorkBuddyLoginStatus,
  WorkBuddyModelsInfo,
  WorkBuddyPluginInfo,
  WorkBuddySettings,
  WorkBuddySite,
  WorkBuddyState,
  WorkBuddySyncResult,
} from '@/api/workbuddy';

/**
 * WorkBuddy 面板的纯逻辑：协议内容的规范化（缺的补上、认不得的丢掉、文字里像令牌的抹掉）、状态到标签与文案的映射、
 * 时间与余额的格式化、设置表单与导入文本的预检、展示用的列表。不依赖 Vue，面板和 tests/workbuddy.test.mjs 共用。
 * 所有给人看的文字都经 t()；返回文字的函数要在渲染时调用，语言切换才会跟着变。
 */

/* ---------- 站点 ---------- */

export const SITES: WorkBuddySite[] = ['cn', 'intl', 'workbuddy'];
export const DEFAULT_SITE: WorkBuddySite = 'cn';

export function siteLabel(site: string): string {
  if (site === 'cn') return t('国内站');
  if (site === 'intl') return t('官方国际站');
  if (site === 'workbuddy') return t('旧桌面端国际版');
  return site || '—';
}

function isSite(value: unknown): value is WorkBuddySite {
  return value === 'cn' || value === 'intl' || value === 'workbuddy';
}

/** 导入时选的站点：auto 是「自动识别」（下拉框里空字符串会被当成没选，所以用一个字） */
export type ImportSiteChoice = WorkBuddySite | 'auto';

/**
 * 交给插件的 site 参数：自动识别时不带它。插件按「凭证自己写的站点 → 凭证里的 domain / realm → site 参数 → 国内站」的顺序定站点，
 * site 参数只在凭证里没有可判断的信息时才用；自动识别时不带参数，结果就是国内站，和带 cn 一样，所以只有管理员明确选了站点才带。
 */
export function importSiteParam(choice: string): WorkBuddySite | undefined {
  return isSite(choice) ? choice : undefined;
}

/* ---------- 文字安全：令牌不进界面 ---------- */

/**
 * 插件承诺响应里没有令牌，这里再兜一层：抹掉文字里长得像令牌的片段（Bearer 头、JWT、token=… 这类键值、
 * 常见前缀的密钥、32 位以上的十六进制串、32 位以上大小写数字混合的串）。普通句子、模型 id（全小写带连字符）、
 * 带连字符的 UUID、不带凭证的网址都不受影响。
 */
export function redactSecrets(text: string): string {
  return (
    text
      .replace(/\b(Bearer)\s+[A-Za-z0-9._~+/=-]{8,}/gi, '$1 ***')
      .replace(/\beyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}(?:\.[A-Za-z0-9_-]*)?/g, '***')
      .replace(
        /\b((?:access|refresh|id|device|auth)?[_-]?token|secret|password|passwd|api[_-]?key|authorization|credential)(["']?\s*[:=]\s*["']?)[A-Za-z0-9._~+/%=_-]{8,}/gi,
        '$1$2***',
      )
      .replace(/\b(?:sk|pk|rk|ghp|gho|ghu|ghs|github_pat|xox[abprs])[-_][A-Za-z0-9_-]{16,}/g, '***')
      // WorkBuddy 的静态 API Key（ck_… / pt_…）
      .replace(/\b(?:ck|pt)_[A-Za-z0-9_-]{6,}/g, '***')
      .replace(/\b[0-9a-fA-F]{32,}\b/g, '***')
      .replace(/[A-Za-z0-9_-]{32,}/g, (run) =>
        /[A-Z]/.test(run) && /[a-z]/.test(run) && /\d/.test(run) ? '***' : run,
      )
  );
}

/** 插件给的一段说明文字：去掉控制字符、抹掉令牌样的片段、限长。不是字符串时为空 */
export function safeText(value: unknown, max = 300): string {
  if (typeof value !== 'string') return '';
  // eslint-disable-next-line no-control-regex
  const flat = value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '').trim();
  const clean = redactSecrets(flat);
  return clean.length > max ? `${clean.slice(0, max - 1)}…` : clean;
}

/** 插件报告失败时给人看的话 */
export function failureText(failure: Pick<RpcFailure, 'message'>): string {
  return safeText(failure.message) || t('操作失败');
}

/** 授权链接只在是 http(s) 绝对地址、不带账号口令时才当链接用；否则只能当文字看 */
export function authLink(url: unknown): string | null {
  return typeof url === 'string' ? webLink(url) : null;
}

/* ---------- 时间 ---------- */

/** 把线上的时间读成毫秒：ISO-8601 字符串，也认秒 / 毫秒的数字（或数字串）；读不出来是 null */
export function parseTime(value: unknown): number | null {
  if (typeof value === 'number') {
    if (!Number.isFinite(value) || value <= 0) return null;
    return value < 1e11 ? Math.round(value * 1000) : Math.round(value);
  }
  if (typeof value !== 'string') return null;
  const text = value.trim();
  if (!text) return null;
  if (/^\d+(\.\d+)?$/.test(text)) return parseTime(Number(text));
  const parsed = Date.parse(text);
  return Number.isNaN(parsed) ? null : parsed;
}

/** 规范成 ISO 字符串，读不出来是空串 */
export function toIso(value: unknown): string {
  const ms = parseTime(value);
  return ms === null ? '' : new Date(ms).toISOString();
}

/**
 * 距现在多久（过去或将来）；没有时间返回 —。按最近的整数取整，所以刚签发、有效两小时的令牌读作「2 小时后」，
 * 而不是「1 小时后」；到了下一级的整点就进位（59 分 40 秒是「1 小时」，不是「60 分钟」）。now 可注入，测试用
 */
export function relativeTime(value: unknown, now: number = Date.now()): string {
  const at = parseTime(value);
  if (at === null) return '—';
  const delta = at - now;
  const future = delta > 0;
  const span = Math.abs(delta);
  if (span < 60_000) return future ? t('1 分钟内') : t('刚刚');
  const minutes = Math.round(span / 60_000);
  if (minutes < 60) {
    return future ? t('{p0} 分钟后', { p0: minutes }) : t('{p0} 分钟前', { p0: minutes });
  }
  const hours = Math.round(span / 3_600_000);
  if (hours < 24) {
    return future ? t('{p0} 小时后', { p0: hours }) : t('{p0} 小时前', { p0: hours });
  }
  const days = Math.round(span / 86_400_000);
  if (days < 90) return future ? t('{p0} 天后', { p0: days }) : t('{p0} 天前', { p0: days });
  return formatDateTime(new Date(at).toISOString());
}

/** 浏览器和宿主的时钟允许差这么多：差在这之内的「将来」时间，对已经发生的事一律当作刚刚 */
export const CLOCK_SKEW_MS = 2 * 60_000;

/**
 * 已经发生的事（最近使用、余额核对、模型同步、活动）距现在多久。比 relativeTime 多一条：两边时钟差几秒，
 * 刚发生的事不会被写成「1 分钟内」这种将来的说法，而是「刚刚」。
 */
export function pastTime(value: unknown, now: number = Date.now()): string {
  const at = parseTime(value);
  if (at === null) return '—';
  return relativeTime(value, at > now && at - now <= CLOCK_SKEW_MS ? at : now);
}

/** 绝对时间，悬停提示用；读不出来是空串（这样 title 属性不会显示 —） */
export function absoluteTime(value: unknown): string {
  const at = parseTime(value);
  return at === null ? '' : formatDateTime(new Date(at).toISOString());
}

/** mm:ss；一小时以上是 h:mm:ss。向上取整，所以倒计时到 00:00 之前一直显示至少 00:01 */
export function formatCountdown(ms: number): string {
  const total = Number.isFinite(ms) ? Math.max(0, Math.ceil(ms / 1000)) : 0;
  const pad = (n: number) => String(n).padStart(2, '0');
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  const seconds = total % 60;
  return hours > 0 ? `${hours}:${pad(minutes)}:${pad(seconds)}` : `${pad(minutes)}:${pad(seconds)}`;
}

/** 一次登录还剩多久；没有到期时间时 remainingMs 是 null。over：到期时间已过（状态仍以插件报告的为准） */
export function loginCountdown(
  login: Pick<WorkBuddyLogin, 'expiresAt'>,
  now: number = Date.now(),
): { remainingMs: number | null; text: string; over: boolean } {
  const end = parseTime(login.expiresAt);
  if (end === null) return { remainingMs: null, text: '—', over: false };
  const remainingMs = end - now;
  return { remainingMs, text: formatCountdown(remainingMs), over: remainingMs <= 0 };
}

/** 登录没有成功时对话框里的标题 */
export function loginEndedTitle(status: string): string {
  if (status === 'expired') return t('登录已过期');
  if (status === 'cancelled') return t('登录已取消');
  if (status === 'done') return t('登录完成');
  return t('登录失败');
}

/** 360 → 6 小时；90 → 1 小时 30 分钟；1500 → 1 天 1 小时；不足 1 分钟或不是数字是 — */
export function formatMinutes(minutes: number): string {
  const whole = Number.isFinite(minutes) ? Math.round(minutes) : 0;
  if (whole <= 0) return '—';
  const days = Math.floor(whole / 1440);
  const hours = Math.floor((whole % 1440) / 60);
  const rest = whole % 60;
  const parts: string[] = [];
  if (days) parts.push(t('{p0} 天', { p0: days }));
  if (hours) parts.push(t('{p0} 小时', { p0: hours }));
  if (rest || parts.length === 0) parts.push(t('{p0} 分钟', { p0: rest }));
  return parts.join(' ');
}

/* ---------- 账号 ---------- */

export type TagType = 'success' | 'warning' | 'danger' | 'info';
export interface StatusTag {
  type: TagType;
  label: string;
}

export function accountStatusTag(status: string): StatusTag {
  switch (status) {
    case 'ok':
      return { type: 'success', label: t('正常') };
    case 'expiring':
      return { type: 'warning', label: t('即将过期') };
    case 'reauth':
      return { type: 'danger', label: t('需要重新登录') };
    case 'error':
      return { type: 'danger', label: t('异常') };
    case 'unregistered':
      return { type: 'warning', label: t('未登记') };
    default:
      return { type: 'info', label: status || t('未知') };
  }
}

/** 悬停在状态上的说明：插件给的 statusNote 优先；没有时按状态给一句固定的话 */
export function accountStatusNote(
  account: Pick<WorkBuddyAccount, 'status' | 'statusNote'>,
): string {
  if (account.statusNote) return account.statusNote;
  if (account.status === 'expiring') return t('令牌快到期了');
  if (account.status === 'reauth') return t('刷新令牌也已失效，需要重新登录');
  if (account.status === 'unregistered') return t('宿主里没有对应的账号，可以重新登记');
  return '';
}

/** 需要管理员处理的状态 */
export function needsAttention(status: string): boolean {
  return status === 'reauth' || status === 'error' || status === 'unregistered';
}

export function formatAmount(value: number): string {
  if (!Number.isFinite(value)) return '—';
  return new Intl.NumberFormat(locale.value, { maximumFractionDigits: 2 }).format(value);
}

export type CreditsTone = 'ok' | 'low' | 'empty';
export interface CreditsView {
  /** 1,250 / 5,000；没有总额时只有剩余 */
  text: string;
  /** 剩余占总额的比例（0..1）；没有总额时是 null */
  ratio: number | null;
  tone: CreditsTone;
  checkedText: string;
  checkedAbsolute: string;
}

/** 积分的展示；还没查过（null）时返回 null */
export function creditsView(
  credits: WorkBuddyCredits | null,
  now: number = Date.now(),
): CreditsView | null {
  if (!credits) return null;
  const { remaining, total } = credits;
  const ratio = total > 0 ? Math.min(1, Math.max(0, remaining / total)) : null;
  const tone: CreditsTone =
    remaining <= 0 ? 'empty' : ratio !== null && ratio <= 0.1 ? 'low' : 'ok';
  return {
    text:
      total > 0 ? `${formatAmount(remaining)} / ${formatAmount(total)}` : formatAmount(remaining),
    ratio,
    tone,
    checkedText: pastTime(credits.checkedAt, now),
    checkedAbsolute: absoluteTime(credits.checkedAt),
  };
}

export interface ExpiryView {
  text: string;
  absolute: string;
  expired: boolean;
}

/** 令牌的到期时间：几天后 / 几小时后；已经过了是「已过期」 */
export function expiryView(expiresAt: unknown, now: number = Date.now()): ExpiryView {
  const at = parseTime(expiresAt);
  if (at === null) return { text: '—', absolute: '', expired: false };
  const expired = at <= now;
  return {
    text: expired ? t('已过期') : relativeTime(expiresAt, now),
    absolute: absoluteTime(expiresAt),
    expired,
  };
}

export interface AccountRowActions {
  refresh: boolean;
  check: boolean;
  /** 只有未登记到宿主的账号 */
  register: boolean;
  /** 刷新令牌已失效的账号：只能重新登录 */
  relogin: boolean;
}

export interface AccountRowView {
  key: string;
  accountId: string;
  title: string;
  uid: string;
  enterprise: boolean;
  site: WorkBuddySite | string;
  siteText: string;
  status: WorkBuddyAccountStatus | string;
  tag: StatusTag;
  note: string;
  attention: boolean;
  expiry: ExpiryView;
  credits: CreditsView | null;
  models: number;
  lastUsedText: string;
  lastUsedAbsolute: string;
  actions: AccountRowActions;
}

export function accountActions(status: string): AccountRowActions {
  return {
    // 刷新令牌已失效时刷新不会成功，留着只会误导；换成重新登录
    refresh: status !== 'reauth',
    check: true,
    register: status === 'unregistered',
    relogin: status === 'reauth',
  };
}

/** 账号表里的一行要显示的全部内容；顺序保持插件给的顺序 */
export function accountRows(
  accounts: readonly WorkBuddyAccount[],
  now: number = Date.now(),
): AccountRowView[] {
  return accounts.map((account) => ({
    key: account.accountId,
    accountId: account.accountId,
    title: account.nickname || account.accountId,
    uid: account.uid,
    enterprise: account.enterprise,
    site: account.site,
    siteText: siteLabel(account.site),
    status: account.status,
    tag: accountStatusTag(account.status),
    note: accountStatusNote(account),
    attention: needsAttention(account.status),
    expiry: expiryView(account.expiresAt, now),
    credits: creditsView(account.credits, now),
    models: account.models,
    lastUsedText: pastTime(account.lastUsedAt, now),
    lastUsedAbsolute: absoluteTime(account.lastUsedAt),
    actions: accountActions(account.status),
  }));
}

/* ---------- 插件与模型的总览 ---------- */

export type HealthTone = 'on' | 'warn' | 'bad';

/** 号池因上游限制了账号而暂停派发：还要暂停几分钟（插件向上取整，至少 1） */
export interface PoolHold {
  minutes: number;
}

/**
 * 号池暂停派发时，插件在 plugin.hold 里给还要暂停的秒数，同时在 plugin.note 的最前面写一句「上游限制了账号，派发已暂停 N 分钟」；
 * 网关没能注册的原因（如果有）接在「；」后面。管理员只能从这里知道 WorkBuddy 的全部请求都停了，所以认出来，用面板自己（可翻译）的
 * 文案重写，不把插件的中文原样摆给英文界面看。数字读 plugin.hold，不靠解析中文；没有 plugin.hold 的早期插件才解析 note 里的那句话
 * （下面这个正则）。认不出来的说明照旧当普通说明显示。
 */
const POOL_HOLD_NOTE = /^上游限制了账号，派发已暂停 ([1-9]\d{0,3}) 分钟(?:；([\s\S]*))?$/; // plugin-text

/** 把 plugin.note 拆成「暂停派发」和「其余的说明」（早期插件的写法，没有 plugin.hold 时用） */
export function splitPluginNote(note: string): { hold: PoolHold | null; rest: string } {
  const match = POOL_HOLD_NOTE.exec(note);
  if (!match) return { hold: null, rest: note };
  return { hold: { minutes: Number(match[1]) }, rest: (match[2] ?? '').trim() };
}

/**
 * 号池暂停派发的情况和 plugin.note 里「其余的说明」。有 plugin.hold 就以它为准（秒数向上取整成分钟，至少 1，和插件自己写在
 * note 里的分钟数一致），没有才退回解析 note
 */
export function poolHoldOf(plugin: Pick<WorkBuddyPluginInfo, 'note' | 'hold'>): {
  hold: PoolHold | null;
  rest: string;
} {
  const parsed = splitPluginNote(plugin.note);
  const seconds = plugin.hold?.remainingSeconds;
  if (typeof seconds === 'number' && Number.isFinite(seconds) && seconds > 0) {
    // note 里那句话认得出就去掉它；认不出（措辞变了）整条留作说明，宁可重复一句也不丢信息
    return {
      hold: { minutes: Math.max(1, Math.ceil(seconds / 60)) },
      rest: parsed.hold ? parsed.rest : plugin.note,
    };
  }
  return parsed;
}

/** 暂停提示的标题：一句话说清发生了什么、还要多久 */
export function poolHoldTitle(hold: PoolHold): string {
  return t('上游限制了账号，派发已暂停 {p0} 分钟', { p0: hold.minutes });
}

/** 暂停提示的补充：暂停期间的影响，以及什么时候、怎么恢复（限制只在这几种情形下提前解除，刷新令牌不算） */
export function poolHoldHint(): string {
  return t(
    '暂停期间所有 WorkBuddy 账号都不派请求，到期自动恢复；被限制的账号要重新登录、导入新凭证，或检查余额成功，才能提前恢复。',
  );
}

export interface PluginHealth {
  tone: HealthTone;
  headline: string;
  detail: string;
  /** 号池正在暂停派发；没有暂停是 null */
  hold: PoolHold | null;
}

export function pluginHealth(plugin: WorkBuddyPluginInfo): PluginHealth {
  // 暂停派发那一句另行显示（见 poolHoldTitle），说明里只留其余的部分
  const { hold, rest } = poolHoldOf(plugin);
  if (!plugin.hostSupport) {
    return {
      tone: 'bad',
      headline: t('宿主版本不支持'),
      detail:
        rest || t('宿主缺少 WorkBuddy 需要的扩展点，请求不会被转给插件。升级宿主后重载插件。'),
      hold,
    };
  }
  if (!plugin.registered) {
    return {
      tone: 'warn',
      headline: t('未向宿主注册'),
      detail: rest || t('插件还没有把自己登记到宿主，请求不会被转给它。'),
      hold,
    };
  }
  // 暂停派发期间不亮绿灯：插件在运行、也登记了，但没有请求会派给它
  return {
    tone: hold ? 'warn' : 'on',
    headline: t('运行中'),
    detail: rest || t('已向宿主注册'),
    hold,
  };
}

export interface SyncView {
  tone: 'none' | 'ok' | 'failed';
  label: string;
  timeText: string;
  timeAbsolute: string;
  note: string;
}

export function lastSyncView(models: WorkBuddyModelsInfo, now: number = Date.now()): SyncView {
  const at = parseTime(models.lastSyncAt);
  if (at === null) {
    return {
      tone: 'none',
      label: t('尚未同步'),
      timeText: '',
      timeAbsolute: '',
      note: models.lastSyncNote,
    };
  }
  return {
    tone: models.lastSyncOk ? 'ok' : 'failed',
    label: models.lastSyncOk ? t('同步成功') : t('同步失败'),
    timeText: pastTime(models.lastSyncAt, now),
    timeAbsolute: absoluteTime(models.lastSyncAt),
    note: models.lastSyncNote,
  };
}

export interface OverviewStats {
  accounts: number;
  attention: number;
  models: number;
  enabled: number;
  unpriced: number;
  offline: number;
}

export function overviewStats(state: WorkBuddyState): OverviewStats {
  return {
    accounts: state.accountsTotal,
    // 状态被截断时只数得到列出来的那些
    attention: state.accounts.filter((account) => needsAttention(account.status)).length,
    models: state.models.count,
    enabled: state.models.enabled,
    // 用插件给的总数，不是列出来的个数（列表只列前面一部分）
    unpriced: state.models.unpricedCount,
    offline: state.models.offlineCount,
  };
}

/** 账号列表只列了一部分时的提示；没截断是空串 */
export function accountsNotice(
  state: Pick<WorkBuddyState, 'accounts' | 'accountsTruncated' | 'accountsTotal'>,
): string {
  if (!state.accountsTruncated) return '';
  const shown = state.accounts.length;
  if (state.accountsTotal > shown) {
    return t('共 {p0} 个账号，只显示前 {p1} 个', { p0: state.accountsTotal, p1: shown });
  }
  // 总数不知道（或列表整个空着）：照实说列了几个
  return shown > 0 ? t('账号太多，只显示前 {p0} 个', { p0: shown }) : t('账号太多，这里列不出来');
}

/** 总数比列出来的多出几个；列全了是 0 */
export function unlistedCount(total: number, listed: number): number {
  return Math.max(0, total - listed);
}

/** 「还有 K 个没列出」；列全了是空串 */
export function unlistedNote(total: number, listed: number): string {
  const more = unlistedCount(total, listed);
  return more > 0 ? t('还有 {p0} 个没列出', { p0: more }) : '';
}

/** 同步完成后的一句话 */
export function syncSummary(result: WorkBuddySyncResult): string {
  return t('新增 {p0} 个，已有 {p1} 个，上游已下线 {p2} 个', {
    p0: result.added,
    p1: result.existing,
    p2: result.offline,
  });
}

/**
 * 同步成功后弹出的一句话：数字用面板自己的写法，插件的说明（比如「宿主目录只剩 N 个名额」，它不再重复这三个数）接在后面。
 * 三个数都是 0 时（同步还在后台进行）只说插件的说明，免得写成「新增 0 个，已有 0 个……」。
 */
export function syncMessage(result: WorkBuddySyncResult): string {
  if (result.added + result.existing + result.offline === 0 && result.note) return result.note;
  return result.note
    ? t('{p0}。{p1}', { p0: syncSummary(result), p1: result.note })
    : syncSummary(result);
}

/** 宿主的自定义模型目录是否已满（名额未知时不算满） */
export function catalogFull(models: Pick<WorkBuddyModelsInfo, 'hostCatalogRoom'>): boolean {
  return models.hostCatalogRoom === 0;
}

/** 宿主里的模型 id：前缀 + 小写的上游 id */
export function hostModelId(prefix: string, upstreamId: string): string {
  return `${prefix || 'workbuddy-'}${upstreamId.toLowerCase()}`;
}

/** 列表太长时先显示前 limit 个，其余折起来 */
export function visibleItems<T>(
  items: readonly T[],
  expanded: boolean,
  limit: number,
): { shown: T[]; hidden: number } {
  if (expanded || items.length <= limit) return { shown: [...items], hidden: 0 };
  return { shown: items.slice(0, limit), hidden: items.length - limit };
}

export interface ActivityRowView {
  key: string;
  time: string;
  absolute: string;
  level: WorkBuddyActivity['level'];
  levelLabel: string;
  text: string;
}

export function levelLabel(level: string): string {
  if (level === 'error') return t('错误');
  if (level === 'warn') return t('警告');
  return t('信息');
}

/** 最近活动的每一行：时间写成「几分钟前」，悬停看具体时间 */
export function activityRows(
  activity: readonly WorkBuddyActivity[],
  now: number = Date.now(),
): ActivityRowView[] {
  return activity.map((entry, index) => ({
    key: `${entry.at}-${index}`,
    time: pastTime(entry.at, now),
    absolute: absoluteTime(entry.at),
    level: entry.level,
    levelLabel: levelLabel(entry.level),
    text: entry.text,
  }));
}

/* ---------- 设置 ---------- */

export const SETTINGS_LIMITS = {
  syncIntervalMinutes: { min: 15, max: 10080 },
  refreshAheadMinutes: { min: 5, max: 1440 },
} as const;

/** allowDataUse 默认关：网关转发的是别人的提示词，除非管理员明确打开，否则一律向上游声明为私有 */
export const DEFAULT_SETTINGS: WorkBuddySettings = {
  autoSync: true,
  syncIntervalMinutes: 360,
  refreshAheadMinutes: 60,
  loginProxyChannelId: '',
  allowDataUse: false,
};

export const SETTINGS_FIELDS = [
  'autoSync',
  'syncIntervalMinutes',
  'refreshAheadMinutes',
  'loginProxyChannelId',
  'allowDataUse',
] as const;
export type SettingsField = (typeof SETTINGS_FIELDS)[number];
export type SettingsErrors = Partial<Record<SettingsField, string>>;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** 插件返回的 field 是不是设置表单里的某一项（是才能落到表单项上，否则只能弹提示） */
export function settingsFieldOf(field: string | undefined): SettingsField | null {
  return SETTINGS_FIELDS.find((name) => name === field) ?? null;
}

export function normalizeSettings(raw: unknown): WorkBuddySettings {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const whole = (value: unknown, fallback: number) =>
    typeof value === 'number' && Number.isFinite(value) ? Math.round(value) : fallback;
  return {
    autoSync: source.autoSync !== false,
    syncIntervalMinutes: whole(source.syncIntervalMinutes, DEFAULT_SETTINGS.syncIntervalMinutes),
    refreshAheadMinutes: whole(source.refreshAheadMinutes, DEFAULT_SETTINGS.refreshAheadMinutes),
    loginProxyChannelId:
      typeof source.loginProxyChannelId === 'string' ? source.loginProxyChannelId.trim() : '',
    // 与 autoSync 相反：只有明确写了 true 才算开，缺了、写错了都按关（私有）处理
    allowDataUse: source.allowDataUse === true,
  };
}

export function settingsEqual(a: WorkBuddySettings, b: WorkBuddySettings): boolean {
  return (
    a.autoSync === b.autoSync &&
    a.syncIntervalMinutes === b.syncIntervalMinutes &&
    a.refreshAheadMinutes === b.refreshAheadMinutes &&
    // UUID 不分大小写：插件保存后回显的是规整成小写的值，用户输入的大写不算改动
    a.loginProxyChannelId.trim().toLowerCase() === b.loginProxyChannelId.trim().toLowerCase() &&
    a.allowDataUse === b.allowDataUse
  );
}

function wholeNumber(value: unknown): number | null {
  const number = typeof value === 'string' && value.trim() !== '' ? Number(value) : value;
  return typeof number === 'number' && Number.isInteger(number) ? number : null;
}

function rangeError(min: number, max: number): string {
  return t('请输入 {p0} 到 {p1} 之间的整数', { p0: min, p1: max });
}

/**
 * 保存前的校验，限制与插件一致。通过时 value 是可以交给插件的设置（通道 ID 已去掉首尾空白），
 * 不通过时 value 是 null，errors 按字段给出原因。两个开关只有 true 才算开；allowDataUse 没给就是关。
 */
export function validateSettings(draft: {
  autoSync: unknown;
  syncIntervalMinutes: unknown;
  refreshAheadMinutes: unknown;
  loginProxyChannelId: unknown;
  allowDataUse?: unknown;
}): { value: WorkBuddySettings | null; errors: SettingsErrors } {
  const errors: SettingsErrors = {};
  const interval = wholeNumber(draft.syncIntervalMinutes);
  const { min: intervalMin, max: intervalMax } = SETTINGS_LIMITS.syncIntervalMinutes;
  if (interval === null || interval < intervalMin || interval > intervalMax) {
    errors.syncIntervalMinutes = rangeError(intervalMin, intervalMax);
  }
  const ahead = wholeNumber(draft.refreshAheadMinutes);
  const { min: aheadMin, max: aheadMax } = SETTINGS_LIMITS.refreshAheadMinutes;
  if (ahead === null || ahead < aheadMin || ahead > aheadMax) {
    errors.refreshAheadMinutes = rangeError(aheadMin, aheadMax);
  }
  const channel =
    typeof draft.loginProxyChannelId === 'string' ? draft.loginProxyChannelId.trim() : '';
  if (channel && !UUID.test(channel)) errors.loginProxyChannelId = t('通道 ID 应是 UUID，或者留空');
  if (Object.keys(errors).length > 0 || interval === null || ahead === null) {
    return { value: null, errors };
  }
  return {
    value: {
      autoSync: draft.autoSync === true,
      syncIntervalMinutes: interval,
      refreshAheadMinutes: ahead,
      loginProxyChannelId: channel,
      allowDataUse: draft.allowDataUse === true,
    },
    errors,
  };
}

/* ---------- 导入凭证 ---------- */

/** 宿主对一次面板命令的入参上限（序列化之后的字符数） */
export const RPC_JSON_LIMIT = 65536;

export interface ImportCheck {
  /** 可以交给插件导入 */
  ok: boolean;
  /** 识别到几个账号 */
  count: number;
  /** ok 为 false 时的原因；从不带粘贴内容的任何片段 */
  error: string;
  /** 不挡导入，只提醒 */
  warnings: string[];
}

const TOKEN_KEY = /^(?:access[_-]?token|refresh[_-]?token|token)$/i;

function hasTokenField(value: unknown, depth = 0): boolean {
  if (!value || typeof value !== 'object' || depth > 3) return false;
  return Object.entries(value as Record<string, unknown>).some(([key, item]) =>
    TOKEN_KEY.test(key)
      ? typeof item === 'string' && item.trim() !== ''
      : hasTokenField(item, depth + 1),
  );
}

/**
 * 一份导入内容里的账号条目，认三种写法（和插件、WorkBuddy Manager 导入时一样）：对象数组；
 * {"accounts":[…]}；或者就是一个账号对象。条目是不是对象这里不管，由调用方判断。
 */
export function expandAccountEntries(parsed: unknown): unknown[] {
  if (Array.isArray(parsed)) return parsed;
  if (parsed && typeof parsed === 'object') {
    const wrapped = (parsed as Record<string, unknown>).accounts;
    if (Array.isArray(wrapped)) return wrapped;
  }
  return [parsed];
}

/** 对象里出现这些键，说明它自己就是一个账号，不是只装账号的外壳（和插件的判断一样） */
const ACCOUNT_KEYS = [
  'accessToken',
  'access_token',
  'refreshToken',
  'refresh_token',
  'auth',
  'account',
  'uid',
  'uin',
  'userId',
  'user_id',
];

/**
 * accounts 是数组、对象自己又带着账号自己的字段（令牌、uid……）：分不清是哪一个，整份不导入——
 * 不悄悄只读里面的、丢掉外面的（插件也这样拒绝）。
 */
export function hasAmbiguousWrapper(parsed: unknown): boolean {
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return false;
  const holder = parsed as Record<string, unknown>;
  return Array.isArray(holder.accounts) && ACCOUNT_KEYS.some((key) => key in holder);
}

/** 粘贴的内容最多这么多个字符（和单个文件的上限一样，2 MiB）；再大的请用上传文件，免得页面卡在解析上 */
export const PASTE_MAX_CHARS = 2 * 1024 * 1024;

/** 真正交给插件的文本：去掉 BOM 和首尾空白（预检和提交用同一份） */
export function cleanImportText(text: string): string {
  return text.replace(/^\uFEFF/, '').trim();
}

/**
 * 粘贴的内容在导入前的预检：只挡明显不行的（空、不是 JSON、不是对象或对象数组），省一次往返；
 * 账号凭证是否有效由插件判断。不记录、不回显粘贴的内容。大小不在这里挡：太大的内容会被分批发送（见 importSources）。
 */
export function precheckImport(text: string): ImportCheck {
  const fail = (error: string): ImportCheck => ({ ok: false, count: 0, error, warnings: [] });
  if (text.length > PASTE_MAX_CHARS) return fail(t('粘贴的内容太大，最多 2 MB，请改用上传文件'));
  const body = cleanImportText(text);
  if (!body) return fail(t('请粘贴凭证 JSON'));
  let parsed: unknown;
  try {
    parsed = JSON.parse(body);
  } catch {
    return fail(t('不是有效的 JSON。多个账号请用一个数组 [ … ] 包起来'));
  }
  if (hasAmbiguousWrapper(parsed)) {
    return fail(t('里面既有 accounts 列表，又有账号自己的字段，分不清是哪一个，请拆开'));
  }
  const items = expandAccountEntries(parsed);
  if (items.length === 0) return fail(t('数组是空的'));
  // 来自数组或 accounts 外壳（不是一个孤零零的值）：报错时才能说第几项
  const listed = !(items.length === 1 && items[0] === parsed);
  for (let index = 0; index < items.length; index += 1) {
    const item = items[index];
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      return fail(
        listed
          ? t('第 {p0} 项不是对象', { p0: index + 1 })
          : t('应当是一个对象，或由对象组成的数组'),
      );
    }
  }
  const warnings: string[] = [];
  items.forEach((item, index) => {
    if (!hasTokenField(item) && warnings.length < 3) {
      warnings.push(t('第 {p0} 项里没找到令牌字段，插件可能会跳过它', { p0: index + 1 }));
    }
  });
  return { ok: true, count: items.length, error: '', warnings };
}

export function normalizeImportResult(raw: unknown): WorkBuddyImportResult {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const imported = Array.isArray(source.imported) ? (source.imported as unknown[]) : [];
  const skipped = Array.isArray(source.skipped) ? (source.skipped as unknown[]) : [];
  return {
    imported: imported
      .filter((item): item is Record<string, unknown> => !!item && typeof item === 'object')
      .map((item) => ({
        accountId: typeof item.accountId === 'string' ? item.accountId : '',
        nickname: typeof item.nickname === 'string' ? item.nickname : '',
        site: (isSite(item.site) ? item.site : DEFAULT_SITE) as WorkBuddySite,
        replaced: item.replaced === true,
      })),
    skipped: skipped
      .filter((item): item is Record<string, unknown> => !!item && typeof item === 'object')
      .map((item) => ({
        // 位置从 0 开始；读不出来是 -1（不显示是第几项，免得写错）
        index:
          typeof item.index === 'number' && Number.isInteger(item.index) && item.index >= 0
            ? item.index
            : -1,
        // 插件写的中文原因，原样给人看（只去掉控制字符、抹掉令牌样的片段，放宽长度）
        reason: safeText(item.reason, 500) || t('未说明原因'),
      })),
  };
}

/** 「已导入 2 个，跳过 1 个」 */
export function importRunSummary(imported: number, skipped: number): string {
  return skipped > 0
    ? t('已导入 {p0} 个，跳过 {p1} 个', { p0: imported, p1: skipped })
    : t('已导入 {p0} 个', { p0: imported });
}

export function importSummary(result: WorkBuddyImportResult): string {
  return importRunSummary(result.imported.length, result.skipped.length);
}

/* ---------- 协议内容的规范化 ---------- */

const ACCOUNT_STATUSES: WorkBuddyAccountStatus[] = [
  'ok',
  'expiring',
  'reauth',
  'error',
  'unregistered',
];
const LOGIN_STATUSES: WorkBuddyLoginStatus[] = [
  'pending',
  'done',
  'failed',
  'expired',
  'cancelled',
];

const MAX_ACCOUNTS = 1000;
const MAX_LOGINS = 20;
const MAX_ACTIVITY = 100;
const MAX_IDS = 200;

function object(value: unknown): Record<string, unknown> {
  return (value && typeof value === 'object' && !Array.isArray(value) ? value : {}) as Record<
    string,
    unknown
  >;
}
const str = (value: unknown) => (typeof value === 'string' ? value : '');
const nonNegative = (value: unknown) =>
  typeof value === 'number' && Number.isFinite(value) && value > 0 ? Math.floor(value) : 0;

function normalizeCredits(raw: unknown): WorkBuddyCredits | null {
  if (!raw || typeof raw !== 'object') return null;
  const source = raw as Record<string, unknown>;
  const remaining = Number(source.remaining);
  if (source.remaining === null || source.remaining === undefined || !Number.isFinite(remaining)) {
    return null;
  }
  const total = Number(source.total);
  return {
    remaining,
    total: Number.isFinite(total) ? total : 0,
    checkedAt: toIso(source.checkedAt),
  };
}

/** 一个账号；没有 accountId 的无法操作，返回 null */
export function normalizeAccount(raw: unknown): WorkBuddyAccount | null {
  const source = object(raw);
  const accountId = str(source.accountId).trim();
  if (!accountId) return null;
  const site = isSite(source.site) ? source.site : DEFAULT_SITE;
  const status = ACCOUNT_STATUSES.find((name) => name === source.status);
  return {
    accountId,
    uid: str(source.uid),
    nickname: str(source.nickname).trim(),
    site,
    realm:
      source.realm === 'global' || source.realm === 'cn'
        ? source.realm
        : site === 'cn'
          ? 'cn'
          : 'global',
    enterprise: source.enterprise === true,
    status: status ?? 'error',
    statusNote: safeText(source.statusNote),
    expiresAt: toIso(source.expiresAt),
    lastRefreshAt: toIso(source.lastRefreshAt),
    lastUsedAt: toIso(source.lastUsedAt),
    credits: normalizeCredits(source.credits),
    models: nonNegative(source.models),
    hostRegistered: source.hostRegistered !== false,
  };
}

/** 一次登录；没有 loginId 的返回 null。authUrl 只在 pending 时保留 */
export function normalizeLogin(raw: unknown): WorkBuddyLogin | null {
  const source = object(raw);
  const loginId = str(source.loginId).trim();
  if (!loginId) return null;
  const status = LOGIN_STATUSES.find((name) => name === source.status) ?? 'failed';
  const login: WorkBuddyLogin = {
    loginId,
    site: isSite(source.site) ? source.site : DEFAULT_SITE,
    status,
    authUrl: status === 'pending' ? str(source.authUrl).trim() : '',
    startedAt: toIso(source.startedAt),
    expiresAt: toIso(source.expiresAt),
    message: safeText(source.message),
  };
  const accountId = str(source.accountId).trim();
  if (accountId) login.accountId = accountId;
  return login;
}

function stringList(raw: unknown): string[] {
  if (!Array.isArray(raw)) return [];
  const seen = new Set<string>();
  for (const item of raw) {
    if (typeof item === 'string' && item.trim()) seen.add(item.trim());
    if (seen.size >= MAX_IDS) break;
  }
  return [...seen];
}

function normalizeModels(raw: unknown): WorkBuddyModelsInfo {
  const source = object(raw);
  const unpriced = stringList(source.unpriced);
  const offline = stringList(source.offline);
  return {
    count: nonNegative(source.count),
    enabled: nonNegative(source.enabled),
    unpriced,
    // 总数以插件给的为准（列表只列前面一部分）；没给（旧版插件）或比列出的还少，就是列出来的这些
    unpricedCount: Math.max(nonNegative(source.unpricedCount), unpriced.length),
    offline,
    offlineCount: Math.max(nonNegative(source.offlineCount), offline.length),
    lastSyncAt: toIso(source.lastSyncAt),
    lastSyncOk: source.lastSyncOk === true,
    lastSyncNote: safeText(source.lastSyncNote),
    hostCatalogRoom:
      typeof source.hostCatalogRoom === 'number' && Number.isFinite(source.hostCatalogRoom)
        ? Math.floor(source.hostCatalogRoom)
        : -1,
  };
}

/** 暂停秒数的上限：插件只会给几十分钟，这里防的是读到离谱的数 */
const MAX_HOLD_SECONDS = 31_536_000;

/** plugin.hold：要是个正的有限数才算数，否则当作没有暂停这一项 */
function normalizeHold(raw: unknown): WorkBuddyPluginInfo['hold'] {
  const seconds = object(raw).remainingSeconds;
  if (typeof seconds !== 'number' || !Number.isFinite(seconds) || seconds < 1) return null;
  return { remainingSeconds: Math.min(Math.floor(seconds), MAX_HOLD_SECONDS) };
}

function normalizePlugin(raw: unknown): WorkBuddyPluginInfo {
  const source = object(raw);
  return {
    version: str(source.version),
    sdkVersion: str(source.sdkVersion),
    hostSupport: source.hostSupport !== false,
    registered: source.registered === true,
    note: safeText(source.note),
    hold: normalizeHold(source.hold),
  };
}

function normalizeActivity(raw: unknown): WorkBuddyActivity[] {
  if (!Array.isArray(raw)) return [];
  const rows: WorkBuddyActivity[] = [];
  for (const item of raw) {
    const source = object(item);
    const text = safeText(source.text);
    if (!text) continue;
    rows.push({
      at: toIso(source.at),
      level: source.level === 'error' || source.level === 'warn' ? source.level : 'info',
      text,
    });
    if (rows.length >= MAX_ACTIVITY) break;
  }
  return rows;
}

/** panel.state 的返回补成完整的 State，页面就不用再到处判断缺了什么 */
export function normalizeState(raw: unknown): WorkBuddyState {
  const source = object(raw);
  const vendor = object(source.vendor);
  const accounts = (Array.isArray(source.accounts) ? source.accounts : [])
    .slice(0, MAX_ACCOUNTS)
    .map(normalizeAccount)
    .filter((account): account is WorkBuddyAccount => account !== null);
  const logins = (Array.isArray(source.logins) ? source.logins : [])
    .slice(0, MAX_LOGINS)
    .map(normalizeLogin)
    .filter((login): login is WorkBuddyLogin => login !== null);
  // 状态放不下时插件只带前面一部分账号，并给出真正的总数；没截断时总数就是列出来的个数
  const total = Math.max(nonNegative(source.accountsTotal), accounts.length);
  return {
    plugin: normalizePlugin(source.plugin),
    vendor: {
      name: str(vendor.name) || 'WorkBuddy',
      modelPrefix: str(vendor.modelPrefix) || 'workbuddy-',
    },
    settings: normalizeSettings(source.settings),
    accounts,
    accountsTruncated: source.accountsTruncated === true || total > accounts.length,
    accountsTotal: total,
    logins,
    models: normalizeModels(source.models),
    activity: normalizeActivity(source.activity),
  };
}

export function normalizeSyncResult(raw: unknown): WorkBuddySyncResult {
  const source = object(raw);
  return {
    added: nonNegative(source.added),
    existing: nonNegative(source.existing),
    offline: nonNegative(source.offline),
    note: safeText(source.note),
  };
}

/** 还在等授权的登录 */
export function pendingLogins(logins: readonly WorkBuddyLogin[]): WorkBuddyLogin[] {
  return logins.filter((login) => login.status === 'pending');
}
