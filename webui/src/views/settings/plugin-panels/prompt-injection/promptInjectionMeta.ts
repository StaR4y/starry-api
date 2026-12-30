import { t } from '@/i18n';
import { formatDateTime } from '@/utils/format';
import type {
  InjectionLimits,
  InjectionMatch,
  InjectionMode,
  InjectionPlace,
  InjectionProtocol,
  InjectionRule,
  InjectionRuleStats,
  InjectionRuleSummary,
  InjectionSchedule,
  InjectionStreaming,
  InjectionState,
  InjectionSystem,
  InjectionTemplateDraft,
  InjectionTemplateSummary,
  InjectionTools,
  InjectionVariable,
} from '@/api/promptInjection';

/**
 * 提示词注入面板的纯逻辑：规则的默认值与规范化、校验（与插件的校验同一套限制）、给人看的位置 / 范围 / 条件文案、
 * 一句话摘要、字节与 token 估算、导入导出文件的解析。不依赖 Vue，面板和 tests/promptInject.test.mjs 共用。
 * 所有给人看的文字都经 t()；返回文字的函数要在渲染时调用，语言切换才会跟着变。
 */

/* ---------- 限制 ---------- */

/** 插件没返回 limits 时的默认值（与插件一致：整份状态要装进一次 64 KiB 的回复，所以规则最多 50 条） */
export const DEFAULT_LIMITS: InjectionLimits = {
  maxRules: 50,
  maxRuleTextBytes: 40_000,
  maxListItems: 50,
  maxNameChars: 60,
};
export const MAX_ITEM_CHARS = 120;
export const MAX_NOTE_CHARS = 200;
export const MAX_MARKER_CHARS = 200;
export const MAX_DESCRIPTION_CHARS = 200;
export const MAX_TAGS = 8;
export const MAX_TAG_CHARS = 24;
export const RULE_ID_PATTERN = /^[a-z0-9][a-z0-9_-]{0,47}$/;
export const TEMPLATE_ID_PATTERN = /^[a-z0-9][a-z0-9._-]{0,63}$/;

export const PROTOCOLS: InjectionProtocol[] = ['openai', 'anthropic', 'gemini'];
const PROTOCOL_LABELS: Record<InjectionProtocol, string> = {
  openai: 'OpenAI',
  anthropic: 'Anthropic',
  gemini: 'Gemini',
};

export function protocolLabel(protocol: string): string {
  return PROTOCOL_LABELS[protocol as InjectionProtocol] ?? protocol;
}

/* ---------- 大小与估算 ---------- */

/** UTF-8 字节数（插件和宿主的上限都按字节算） */
export function byteLength(text: string): number {
  return new TextEncoder().encode(text).length;
}

/** 估算 token：ASCII 字符 / 4，加上其它字符 × 1.2，向上取整；与插件的估算同一个公式 */
export function estimateTokens(text: string): number {
  let ascii = 0;
  let other = 0;
  for (const char of text) {
    if ((char.codePointAt(0) ?? 0) < 128) ascii += 1;
    else other += 1;
  }
  return Math.ceil(ascii / 4 + other * 1.2);
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '—';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  const unit = (value: number, name: string) =>
    `${value >= 100 ? Math.round(value) : value.toFixed(1)} ${name}`;
  const kib = bytes / 1024;
  if (kib < 1024) return unit(kib, 'KiB');
  const mib = kib / 1024;
  return mib < 1024 ? unit(mib, 'MiB') : unit(mib / 1024, 'GiB');
}

/** 约 9.3k tokens / 约 320 tokens */
export function formatTokens(tokens: number): string {
  if (!Number.isFinite(tokens) || tokens < 0) return '—';
  const short =
    tokens < 1000
      ? String(Math.round(tokens))
      : `${(tokens / 1000).toFixed(tokens >= 10_000 ? 0 : 1)}k`;
  return t('约 {p0} tokens', { p0: short });
}

export function formatPercent(part: number, whole: number): string {
  if (!whole) return '—';
  const value = (part / whole) * 100;
  return `${value >= 10 || value === 0 ? Math.round(value) : value.toFixed(1)}%`;
}

/* ---------- 时间 ---------- */

/** 距现在多久；没有时间返回 —。now 可注入，测试用 */
export function relativeTime(value: string | null | undefined, now: number = Date.now()): string {
  if (!value) return '—';
  const at = Date.parse(value);
  if (Number.isNaN(at)) return '—';
  const elapsed = now - at;
  if (elapsed < 60_000) return t('刚刚');
  if (elapsed < 3_600_000) return t('{p0} 分钟前', { p0: Math.floor(elapsed / 60_000) });
  if (elapsed < 86_400_000) return t('{p0} 小时前', { p0: Math.floor(elapsed / 3_600_000) });
  if (elapsed < 7 * 86_400_000) return t('{p0} 天前', { p0: Math.floor(elapsed / 86_400_000) });
  return formatDateTime(value);
}

/** 时分秒；解析不了就原样返回 */
export function clockTime(value: string): string {
  const at = new Date(value);
  if (Number.isNaN(at.getTime())) return value;
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(at.getHours())}:${pad(at.getMinutes())}:${pad(at.getSeconds())}`;
}

/** 把 Date 写成 el-date-picker 用的 yyyy-MM-ddTHH:mm（本地时间） */
export function localDateTime(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

const WEEKDAYS = [
  () => t('周一'),
  () => t('周二'),
  () => t('周三'),
  () => t('周四'),
  () => t('周五'),
  () => t('周六'),
  () => t('周日'),
];

/** 1..7 → 周一..周日 */
export function weekdayLabel(day: number): string {
  return WEEKDAYS[day - 1]?.() ?? String(day);
}

export const ALL_DAYS = [1, 2, 3, 4, 5, 6, 7];

function joinList(items: string[]): string {
  return items.join(t('、'));
}

/** 每天 / 工作日 / 周末 / 周一、周三 */
export function daysLabel(days: number[]): string {
  const sorted = [...new Set(days)].filter((day) => day >= 1 && day <= 7).sort((a, b) => a - b);
  if (sorted.length === 0 || sorted.length === 7) return t('每天');
  if (sorted.join() === '1,2,3,4,5') return t('工作日');
  if (sorted.join() === '6,7') return t('周末');
  return joinList(sorted.map(weekdayLabel));
}

/** 常用时区；完整列表来自浏览器，取不到时用这一份 */
const COMMON_ZONES = [
  'Asia/Shanghai',
  'Asia/Hong_Kong',
  'Asia/Taipei',
  'Asia/Tokyo',
  'Asia/Seoul',
  'Asia/Singapore',
  'Asia/Kolkata',
  'Asia/Dubai',
  'Europe/London',
  'Europe/Berlin',
  'Europe/Paris',
  'Europe/Moscow',
  'America/New_York',
  'America/Chicago',
  'America/Denver',
  'America/Los_Angeles',
  'America/Sao_Paulo',
  'Australia/Sydney',
  'UTC',
];

export function timezoneChoices(current: string): string[] {
  let all: string[] = [];
  try {
    all = Intl.supportedValuesOf('timeZone');
  } catch {
    all = [];
  }
  const rest = all.filter((zone) => !COMMON_ZONES.includes(zone));
  const list = [...COMMON_ZONES, ...rest];
  return current && !list.includes(current) ? [current, ...list] : list;
}

/** 浏览器认不认这个时区名（插件按 java.time.ZoneId 校验，这里只做快速提示） */
export function isKnownTimezone(zone: string): boolean {
  if (!zone.trim()) return false;
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: zone });
    return true;
  } catch {
    return false;
  }
}

/* ---------- 位置 ---------- */

export interface PlacementOption {
  key: string;
  place: InjectionPlace;
  mode: InjectionMode;
  /** 选项卡片的标题，如「末尾」 */
  title: () => string;
  /** 一句话说清它做什么 */
  hint: () => string;
  /** 副作用；有就用警示色显示 */
  caution?: () => string;
}

export function placementKey(place: InjectionPlace, mode: InjectionMode): string {
  return `${place}:${mode}`;
}

export function placeLabel(place: InjectionPlace): string {
  if (place === 'first-user') return t('第一条用户消息');
  if (place === 'last-user') return t('最后一条用户消息');
  return t('系统提示词');
}

export function modeLabel(place: InjectionPlace, mode: InjectionMode): string {
  if (place === 'system') {
    if (mode === 'before') return t('开头');
    if (mode === 'replace') return t('替换');
    return t('末尾');
  }
  return mode === 'before' ? t('前面') : t('后面');
}

/** 「系统提示词 · 末尾」 */
export function placementLabel(place: InjectionPlace, mode: InjectionMode): string {
  return `${placeLabel(place)} · ${modeLabel(place, mode)}`;
}

export const PLACEMENTS: PlacementOption[] = [
  {
    key: 'system:after',
    place: 'system',
    mode: 'after',
    title: () => t('末尾'),
    hint: () => t('接在客户端自己的 system 之后；客户端没有 system 时新建一条。最常用。'),
  },
  {
    key: 'system:before',
    place: 'system',
    mode: 'before',
    title: () => t('开头'),
    hint: () => t('放在客户端自己的 system 之前，适合先声明身份或边界。'),
  },
  {
    key: 'system:replace',
    place: 'system',
    mode: 'replace',
    title: () => t('替换'),
    hint: () => t('丢掉客户端自己的 system，只用这一段。'),
    caution: () => t('客户端设定的角色、规则和工具说明都会失效。'),
  },
  {
    key: 'first-user:before',
    place: 'first-user',
    mode: 'before',
    title: () => t('前面'),
    hint: () => t('加在整段对话里最早那条用户消息的前面。'),
  },
  {
    key: 'first-user:after',
    place: 'first-user',
    mode: 'after',
    title: () => t('后面'),
    hint: () => t('加在整段对话里最早那条用户消息的后面。每轮请求里位置不变，前缀缓存不受影响。'),
  },
  {
    key: 'last-user:before',
    place: 'last-user',
    mode: 'before',
    title: () => t('前面'),
    hint: () => t('加在最近一条用户提问的前面，工具返回的结果不算。'),
    caution: () => t('上一轮的消息不再带这段，前缀缓存会在每个新回合失效。'),
  },
  {
    key: 'last-user:after',
    place: 'last-user',
    mode: 'after',
    title: () => t('后面'),
    hint: () => t('加在最近一条用户提问的后面，模型最容易遵守；工具返回的结果不算。'),
    caution: () => t('上一轮的消息不再带这段，前缀缓存会在每个新回合失效。'),
  },
];

export const PLACE_GROUPS: InjectionPlace[] = ['system', 'first-user', 'last-user'];

export function placementsOf(place: InjectionPlace): PlacementOption[] {
  return PLACEMENTS.filter((option) => option.place === place);
}

/* ---------- 规则的默认值与规范化 ---------- */

export function emptyMatch(): InjectionMatch {
  return {
    protocols: [],
    models: [],
    excludeModels: [],
    keys: [],
    excludeKeys: [],
    agents: [],
    paths: [],
    streaming: 'any',
    tools: 'any',
    system: 'any',
  };
}

export function emptySchedule(): InjectionSchedule {
  return { enabled: false, days: [], from: '', to: '', startAt: '', endAt: '' };
}

/** 新建规则的初值：自定义文本，系统提示词末尾，对所有请求生效 */
export function emptyRule(): InjectionRule {
  return {
    id: '',
    name: '',
    note: '',
    enabled: true,
    stopOnMatch: false,
    content: { kind: 'text', templateId: '', text: '' },
    place: 'system',
    mode: 'after',
    match: emptyMatch(),
    schedule: emptySchedule(),
    rollout: 100,
    skipIfContains: '',
  };
}

export function ruleFromTemplate(
  template: Pick<InjectionTemplateSummary, 'id' | 'name'>,
): InjectionRule {
  const rule = emptyRule();
  rule.name = template.name;
  rule.content = { kind: 'template', templateId: template.id, text: '' };
  return rule;
}

function pick<T extends string>(value: unknown, allowed: readonly T[], fallback: T): T {
  return typeof value === 'string' && (allowed as readonly string[]).includes(value)
    ? (value as T)
    : fallback;
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

function stringList(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  const seen = new Set<string>();
  for (const item of value) {
    if (typeof item !== 'string') continue;
    const clean = item.trim();
    if (clean) seen.add(clean);
  }
  return [...seen];
}

/** 把任意值（插件返回的、导入文件里的）整理成完整的规则：缺的字段补默认值，枚举取不到就用默认值 */
export function normalizeRule(raw: unknown): InjectionRule {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const content = (
    source.content && typeof source.content === 'object' ? source.content : {}
  ) as Record<string, unknown>;
  const match = (source.match && typeof source.match === 'object' ? source.match : {}) as Record<
    string,
    unknown
  >;
  const schedule = (
    source.schedule && typeof source.schedule === 'object' ? source.schedule : {}
  ) as Record<string, unknown>;
  const rollout =
    typeof source.rollout === 'number' && Number.isFinite(source.rollout) ? source.rollout : 100;
  return {
    id: text(source.id).trim(),
    name: text(source.name),
    note: text(source.note),
    enabled: source.enabled !== false,
    stopOnMatch: source.stopOnMatch === true,
    content: {
      kind: pick(content.kind, ['template', 'text'], 'text'),
      templateId: text(content.templateId),
      text: text(content.text),
    },
    place: pick(source.place, ['system', 'first-user', 'last-user'], 'system'),
    mode: pick(source.mode, ['before', 'after', 'replace'], 'after'),
    match: {
      protocols: stringList(match.protocols).filter((item): item is InjectionProtocol =>
        PROTOCOLS.includes(item as InjectionProtocol),
      ),
      models: stringList(match.models),
      excludeModels: stringList(match.excludeModels),
      keys: stringList(match.keys),
      excludeKeys: stringList(match.excludeKeys),
      agents: stringList(match.agents),
      paths: stringList(match.paths),
      streaming: pick<InjectionStreaming>(match.streaming, ['any', 'only', 'never'], 'any'),
      tools: pick<InjectionTools>(match.tools, ['any', 'with', 'without'], 'any'),
      system: pick<InjectionSystem>(match.system, ['any', 'absent', 'present'], 'any'),
    },
    schedule: {
      enabled: schedule.enabled === true,
      days: Array.isArray(schedule.days)
        ? [...new Set(schedule.days.filter((day): day is number => Number.isInteger(day)))].sort(
            (a, b) => a - b,
          )
        : [],
      from: text(schedule.from),
      to: text(schedule.to),
      startAt: text(schedule.startAt),
      endAt: text(schedule.endAt),
    },
    rollout,
    skipIfContains: text(source.skipIfContains),
  };
}

/** 复制一条规则：新建（id 留空），名字加「副本」，必要时截到名称上限内 */
export function cloneRule(
  rule: InjectionRule,
  maxNameChars = DEFAULT_LIMITS.maxNameChars,
): InjectionRule {
  const copy = normalizeRule(JSON.parse(JSON.stringify(rule)));
  const suffix = t('（副本）');
  copy.id = '';
  copy.name = `${copy.name.slice(0, Math.max(0, maxNameChars - suffix.length))}${suffix}`;
  return copy;
}

/** 发给插件之前的整理：去空白、去重、用不到的字段清掉（模板规则不带正文），用户消息位置不会是「替换」 */
export function cleanRule(rule: InjectionRule): InjectionRule {
  const copy = normalizeRule(JSON.parse(JSON.stringify(rule)));
  copy.name = copy.name.trim();
  copy.note = copy.note.trim();
  copy.skipIfContains = copy.skipIfContains.trim();
  if (copy.content.kind === 'template') {
    copy.content.text = '';
  } else {
    copy.content.templateId = '';
  }
  if (copy.place !== 'system' && copy.mode === 'replace') copy.mode = 'after';
  copy.rollout = Math.min(100, Math.max(1, Math.round(copy.rollout)));
  return copy;
}

/** 规则内容的签名，编辑器用它判断有没有改动 */
export function ruleSignature(rule: InjectionRule): string {
  return JSON.stringify(cleanRule(rule));
}

/* ---------- 校验 ---------- */

const TIME_OF_DAY = /^([01]\d|2[0-3]):[0-5]\d$/;
const DATE_TIME = /^\d{4}-\d{2}-\d{2}T([01]\d|2[0-3]):[0-5]\d$/;

/**
 * 与插件一致的校验，返回「字段路径 → 原因」；空对象表示可以保存。字段路径与插件返回的 field 同一套：
 * name、note、content.templateId、content.text、place、mode、match.models、schedule.from、rollout、skipIfContains …
 */
export function ruleProblems(
  input: InjectionRule,
  limits: InjectionLimits = DEFAULT_LIMITS,
  templateIds: readonly string[] | null = null,
): Record<string, string> {
  const rule = cleanRule(input);
  const problems: Record<string, string> = {};
  if (!rule.name) problems.name = t('请填写名称');
  else if (rule.name.length > limits.maxNameChars) {
    problems.name = t('名称最多 {p0} 个字符', { p0: limits.maxNameChars });
  }
  if (rule.note.length > MAX_NOTE_CHARS) {
    problems.note = t('备注最多 {p0} 个字符', { p0: MAX_NOTE_CHARS });
  }
  if (rule.content.kind === 'template') {
    if (!rule.content.templateId) problems['content.templateId'] = t('请选择一个模板');
    else if (templateIds && !templateIds.includes(rule.content.templateId)) {
      problems['content.templateId'] = t('模板「{p0}」不存在', { p0: rule.content.templateId });
    }
  } else if (!rule.content.text.trim()) {
    problems['content.text'] = t('请填写要注入的文本');
  } else if (byteLength(rule.content.text) > limits.maxRuleTextBytes) {
    problems['content.text'] = t('正文最多 {p0} 字节（现在 {p1}）', {
      p0: limits.maxRuleTextBytes.toLocaleString('en-US'),
      p1: byteLength(rule.content.text).toLocaleString('en-US'),
    });
  }
  if (input.place !== 'system' && input.mode === 'replace') {
    problems.mode = t('用户消息只能加在前面或后面，不能替换');
  }
  const lists: Array<[string, string[]]> = [
    ['match.models', rule.match.models],
    ['match.excludeModels', rule.match.excludeModels],
    ['match.keys', rule.match.keys],
    ['match.excludeKeys', rule.match.excludeKeys],
    ['match.agents', rule.match.agents],
    ['match.paths', rule.match.paths],
  ];
  for (const [field, items] of lists) {
    if (items.length > limits.maxListItems) {
      problems[field] = t('最多 {p0} 项', { p0: limits.maxListItems });
    } else if (items.some((item) => item.length > MAX_ITEM_CHARS)) {
      problems[field] = t('每项最多 {p0} 个字符', { p0: MAX_ITEM_CHARS });
    }
  }
  const schedule = rule.schedule;
  if (schedule.enabled) {
    if (schedule.days.some((day) => day < 1 || day > 7)) {
      problems['schedule.days'] = t('星期只能是周一到周日');
    }
    const hasFrom = schedule.from !== '';
    const hasTo = schedule.to !== '';
    if (hasFrom !== hasTo) {
      problems[hasFrom ? 'schedule.to' : 'schedule.from'] = t('起止时间要一起填；全天生效就都留空');
    } else if (hasFrom && (!TIME_OF_DAY.test(schedule.from) || !TIME_OF_DAY.test(schedule.to))) {
      problems['schedule.from'] = t('时间格式是 HH:mm');
    } else if (hasFrom && schedule.from === schedule.to) {
      problems['schedule.to'] = t('起止时间不能相同；全天生效就都留空');
    }
    if (schedule.startAt && !DATE_TIME.test(schedule.startAt)) {
      problems['schedule.startAt'] = t('日期时间格式不对');
    }
    if (schedule.endAt && !DATE_TIME.test(schedule.endAt)) {
      problems['schedule.endAt'] = t('日期时间格式不对');
    }
    if (schedule.startAt && schedule.endAt && schedule.endAt <= schedule.startAt) {
      problems['schedule.endAt'] = t('结束日期要晚于开始日期');
    }
  }
  if (!Number.isFinite(input.rollout) || input.rollout < 1 || input.rollout > 100) {
    problems.rollout = t('灰度比例是 1 到 100');
  }
  if (rule.skipIfContains.length > MAX_MARKER_CHARS) {
    problems.skipIfContains = t('最多 {p0} 个字符', { p0: MAX_MARKER_CHARS });
  }
  return problems;
}

export type EditorTab = 'content' | 'place' | 'scope' | 'schedule' | 'advanced';

/** 字段属于编辑器的哪一页；名称和备注在每一页上方，归到内容页 */
export function tabOfField(field: string | undefined): EditorTab {
  if (!field) return 'content';
  if (field.startsWith('place') || field === 'mode') return 'place';
  if (field.startsWith('match')) return 'scope';
  if (field.startsWith('schedule') || field === 'rollout') return 'schedule';
  if (field === 'skipIfContains' || field === 'stopOnMatch') return 'advanced';
  return 'content';
}

/** 每一页上有问题的字段数（页签上的红点） */
export function problemCounts(problems: Record<string, string>): Record<EditorTab, number> {
  const counts: Record<EditorTab, number> = {
    content: 0,
    place: 0,
    scope: 0,
    schedule: 0,
    advanced: 0,
  };
  for (const field of Object.keys(problems)) counts[tabOfField(field)] += 1;
  return counts;
}

/* ---------- 变量 ---------- */

/** 插件没返回 variables 时用的清单（与契约一致） */
export function defaultVariables(): InjectionVariable[] {
  return [
    { name: 'model', description: t('调用方写的模型 ID') },
    { name: 'protocol', description: t('openai / anthropic / gemini') },
    { name: 'date', description: t('日期，如 2026-11-10') },
    { name: 'time', description: t('时间，如 06:30:00') },
    { name: 'datetime', description: t('日期和时间，如 2026-11-10 06:30') },
    { name: 'weekday', description: t('星期（英文全名）') },
    { name: 'timezone', description: t('设置里的时区') },
    { name: 'apiKeyId', description: t('发起请求的 API Key id') },
    { name: 'path', description: t('请求路径') },
    { name: 'stream', description: t('是否流式：true 或 false') },
    { name: 'userAgent', description: t('客户端的 User-Agent') },
    { name: 'rule', description: t('这条规则的名称') },
  ];
}

/* ---------- 范围与条件的文字 ---------- */

/** 最多列几项，其余写「等 N 项」 */
function brief(items: string[], limit = 3): string {
  if (items.length <= limit) return joinList(items);
  return t('{p0} 等 {p1} 项', { p0: joinList(items.slice(0, limit)), p1: items.length });
}

export interface LabelContext {
  /** API Key id 的显示名；没有就显示 id */
  keyName?: (keyId: string) => string;
}

export function protocolsText(protocols: string[]): string {
  return joinList(protocols.map(protocolLabel));
}

export function streamingLabel(value: InjectionStreaming): string {
  if (value === 'only') return t('仅流式');
  if (value === 'never') return t('仅非流式');
  return t('不限流式');
}

export function toolsLabel(value: InjectionTools): string {
  if (value === 'with') return t('仅带工具');
  if (value === 'without') return t('仅不带工具');
  return t('不限工具');
}

export function systemLabel(value: InjectionSystem): string {
  if (value === 'absent') return t('客户端没有 system');
  if (value === 'present') return t('客户端自带 system');
  return t('不限 system');
}

/** 时间窗口：周一至周五 09:00–18:00，2026-11-01 08:00 起 */
export function scheduleText(schedule: InjectionSchedule): string {
  if (!schedule.enabled) return '';
  const parts: string[] = [];
  const days = daysLabel(schedule.days);
  const clock = schedule.from && schedule.to ? `${schedule.from}–${schedule.to}` : '';
  if (days !== t('每天') || !clock) parts.push(days);
  if (clock) parts.push(clock);
  const range = [schedule.startAt.replace('T', ' '), schedule.endAt.replace('T', ' ')];
  if (range[0] && range[1]) parts.push(t('{p0} 至 {p1}', { p0: range[0], p1: range[1] }));
  else if (range[0]) parts.push(t('{p0} 起', { p0: range[0] }));
  else if (range[1]) parts.push(t('到 {p0} 止', { p0: range[1] }));
  return parts.join(' ');
}

/** 「对什么请求」的各个条件，已有的才列；一句话摘要和芯片都用它 */
export function scopeClauses(
  match: InjectionMatch,
  schedule: InjectionSchedule,
  rollout: number,
  context: LabelContext = {},
): string[] {
  const clauses: string[] = [];
  if (match.protocols.length) clauses.push(t('{p0} 协议', { p0: protocolsText(match.protocols) }));
  if (match.models.length) clauses.push(t('模型匹配 {p0}', { p0: brief(match.models) }));
  if (match.excludeModels.length)
    clauses.push(t('排除模型 {p0}', { p0: brief(match.excludeModels) }));
  if (match.keys.length) {
    clauses.push(
      match.keys.length <= 2
        ? t('来自 API Key {p0}', {
            p0: joinList(match.keys.map((id) => context.keyName?.(id) ?? id)),
          })
        : t('来自 {p0} 个指定的 API Key', { p0: match.keys.length }),
    );
  }
  if (match.excludeKeys.length) {
    clauses.push(t('排除 {p0} 个 API Key', { p0: match.excludeKeys.length }));
  }
  if (match.agents.length) clauses.push(t('客户端匹配 {p0}', { p0: brief(match.agents) }));
  if (match.paths.length) clauses.push(t('路径匹配 {p0}', { p0: brief(match.paths) }));
  if (match.streaming !== 'any') clauses.push(streamingLabel(match.streaming));
  if (match.tools !== 'any') clauses.push(toolsLabel(match.tools));
  if (match.system !== 'any') clauses.push(systemLabel(match.system));
  const when = scheduleText(schedule);
  if (when) clauses.push(when);
  if (rollout < 100) clauses.push(t('按 {p0}% 灰度', { p0: rollout }));
  return clauses;
}

interface SentenceRule {
  content: { kind: string; templateId: string; text: string };
  place: InjectionPlace;
  mode: InjectionMode;
  match: InjectionMatch;
  schedule: InjectionSchedule;
  rollout: number;
}

export interface SentenceContext extends LabelContext {
  templates: Pick<InjectionTemplateSummary, 'id' | 'name' | 'tokens'>[];
}

function contentPhrase(rule: SentenceRule, context: SentenceContext): string {
  if (rule.content.kind === 'template') {
    const template = context.templates.find((item) => item.id === rule.content.templateId);
    if (!template) return t('模板「{p0}」', { p0: rule.content.templateId || '?' });
    return t('模板「{p0}」（{p1}）', { p0: template.name, p1: formatTokens(template.tokens) });
  }
  return t('自定义文本（{p0}）', { p0: formatTokens(estimateTokens(rule.content.text)) });
}

function actionPhrase(rule: SentenceRule, content: string): string {
  const key = placementKey(rule.place, rule.mode);
  switch (key) {
    case 'system:before':
      return t('在系统提示词开头加入{p0}', { p0: content });
    case 'system:replace':
      return t('用{p0}替换系统提示词', { p0: content });
    case 'first-user:before':
      return t('在第一条用户消息前加入{p0}', { p0: content });
    case 'first-user:after':
      return t('在第一条用户消息后追加{p0}', { p0: content });
    case 'last-user:before':
      return t('在最后一条用户消息前加入{p0}', { p0: content });
    case 'last-user:after':
      return t('在最后一条用户消息后追加{p0}', { p0: content });
    default:
      return t('在系统提示词末尾追加{p0}', { p0: content });
  }
}

/** 编辑器底部随表单更新的一句话：这条规则会对什么请求做什么 */
export function ruleSentence(rule: SentenceRule, context: SentenceContext): string {
  const clauses = scopeClauses(rule.match, rule.schedule, rule.rollout, context);
  const action = actionPhrase(rule, contentPhrase(rule, context));
  if (!clauses.length) return t('这条规则会对所有请求，{p0}。', { p0: action });
  return t('这条规则会对符合「{p0}」的请求，{p1}。', { p0: clauses.join(' · '), p1: action });
}

/* ---------- 规则卡片上的芯片 ---------- */

export interface Chip {
  key: string;
  text: string;
  tone?: 'primary' | 'warning' | 'danger' | 'muted';
  /** 悬停时显示的完整内容 */
  title?: string;
}

export interface RuleChips {
  where: Chip[];
  what: Chip[];
  scope: Chip[];
  when: Chip[];
}

export function ruleChips(rule: InjectionRuleSummary, context: LabelContext = {}): RuleChips {
  const where: Chip[] = [
    {
      key: 'place',
      text: placementLabel(rule.place, rule.mode),
      tone: rule.mode === 'replace' ? 'warning' : 'primary',
    },
  ];

  const what: Chip[] = [];
  if (rule.content.kind === 'template') {
    const missing = !rule.templateName;
    what.push({
      key: 'source',
      text: missing
        ? t('模板「{p0}」不存在', { p0: rule.content.templateId })
        : t('模板 · {p0}', { p0: rule.templateName }),
      tone: missing ? 'danger' : undefined,
    });
  } else {
    what.push({ key: 'source', text: t('自定义文本') });
  }
  // 内容为空的规则（模板不存在）没有大小可说
  if (rule.bytes > 0 || rule.problems.length === 0) {
    what.push({
      key: 'size',
      text: `${formatBytes(rule.bytes)} · ${formatTokens(rule.tokens)}`,
      tone: 'muted',
    });
  }

  const scope: Chip[] = [];
  const match = rule.match;
  if (match.protocols.length) {
    scope.push({ key: 'protocols', text: protocolsText(match.protocols) });
  }
  const listChip = (key: string, label: string, items: string[], tone?: Chip['tone']) => {
    if (!items.length) return;
    scope.push({ key, text: `${label} ${brief(items)}`, tone, title: items.join('\n') });
  };
  listChip('models', t('模型'), match.models);
  listChip('excludeModels', t('排除模型'), match.excludeModels, 'muted');
  if (match.keys.length) {
    const names = match.keys.map((id) => context.keyName?.(id) ?? id);
    scope.push({
      key: 'keys',
      text: t('API Key {p0}', { p0: brief(names, 2) }),
      title: names.join('\n'),
    });
  }
  if (match.excludeKeys.length) {
    const names = match.excludeKeys.map((id) => context.keyName?.(id) ?? id);
    scope.push({
      key: 'excludeKeys',
      text: t('排除 API Key {p0}', { p0: brief(names, 2) }),
      tone: 'muted',
      title: names.join('\n'),
    });
  }
  listChip('agents', t('客户端'), match.agents);
  listChip('paths', t('路径'), match.paths);
  if (match.streaming !== 'any')
    scope.push({ key: 'streaming', text: streamingLabel(match.streaming) });
  if (match.tools !== 'any') scope.push({ key: 'tools', text: toolsLabel(match.tools) });
  if (match.system !== 'any') scope.push({ key: 'system', text: systemLabel(match.system) });
  if (!scope.length) scope.push({ key: 'all', text: t('所有请求'), tone: 'muted' });

  const when: Chip[] = [];
  const window = scheduleText(rule.schedule);
  if (window) when.push({ key: 'schedule', text: window });
  if (rule.rollout < 100)
    when.push({ key: 'rollout', text: t('灰度 {p0}%', { p0: rule.rollout }) });
  if (rule.stopOnMatch) when.push({ key: 'stop', text: t('命中后停止'), tone: 'muted' });
  if (rule.skipIfContains) {
    when.push({
      key: 'marker',
      text: t('已含标记时跳过'),
      tone: 'muted',
      title: rule.skipIfContains,
    });
  }
  return { where, what, scope, when };
}

/* ---------- 统计与原因 ---------- */

const SKIP_REASONS: Record<string, () => string> = {
  budget: () => t('超出宿主的字节预算'),
  'already-present': () => t('目标文本里已经有标记'),
  'no-user-message': () => t('请求里没有用户消息'),
  unsupported: () => t('这个位置不支持'),
  empty: () => t('内容为空'),
  replaced: () => t('被后面替换系统提示词的规则顶掉了'),
  duplicate: () => t('和前面的规则注入了同一段文字'),
  'host-disabled': () => t('宿主关闭了提示词注入'),
};

export function skipReasonLabel(reason: string): string {
  return SKIP_REASONS[reason]?.() ?? reason;
}

const MISS_REASONS: Record<string, () => string> = {
  'master-disabled': () => t('总开关已关闭'),
  'rule-disabled': () => t('规则已停用'),
  protocol: () => t('协议不在适用范围里'),
  model: () => t('模型不在适用范围里'),
  'model-excluded': () => t('模型被排除了'),
  key: () => t('API Key 不在适用范围里'),
  'key-excluded': () => t('API Key 被排除了'),
  agent: () => t('客户端不在适用范围里'),
  path: () => t('路径不在适用范围里'),
  streaming: () => t('流式条件不符'),
  tools: () => t('工具条件不符'),
  system: () => t('客户端 system 条件不符'),
  schedule: () => t('不在生效的时间里'),
  rollout: () => t('这次没有进入灰度'),
  stopped: () => t('前面的规则已命中并要求停止'),
  duplicate: () => t('和前面的规则注入了同一段文字'),
  'empty-content': () => t('内容为空'),
  'template-missing': () => t('引用的模板不存在'),
  'unsupported-host': () => t('宿主版本不支持这个位置'),
};

/** 规则没匹配上的原因；服务端给了 reasonText 就用它 */
export function missReasonLabel(reason: string, reasonText = ''): string {
  return reasonText || MISS_REASONS[reason]?.() || reason;
}

export interface StatLine {
  key: string;
  label: string;
  value: string;
  title?: string;
  tone?: 'warning' | 'danger';
}

export function ruleStatLines(stats: InjectionRuleStats, now: number = Date.now()): StatLine[] {
  const skippedReasons = Object.entries(stats.skippedBy ?? {})
    .filter(([, count]) => count > 0)
    .map(([reason, count]) => `${skipReasonLabel(reason)} × ${count}`);
  return [
    { key: 'hits', label: t('命中'), value: stats.hits.toLocaleString('en-US') },
    { key: 'applied', label: t('已注入'), value: stats.applied.toLocaleString('en-US') },
    {
      key: 'skipped',
      label: t('被跳过'),
      value: stats.skipped.toLocaleString('en-US'),
      title: skippedReasons.join('\n'),
      tone: stats.skipped > 0 ? 'warning' : undefined,
    },
    { key: 'bytes', label: t('累计注入'), value: formatBytes(stats.bytes) },
    { key: 'last', label: t('最近命中'), value: relativeTime(stats.lastAt, now) },
  ];
}

/* ---------- 候选项 ---------- */

export interface ModelOption {
  id: string;
  name: string;
  provider: string;
}

export interface ModelGroup {
  provider: string;
  options: ModelOption[];
}

/** 模型目录按厂商分组，组内保持目录顺序 */
export function modelGroups(models: ModelOption[]): ModelGroup[] {
  const groups = new Map<string, ModelOption[]>();
  for (const model of models) {
    const provider = model.provider || '—';
    const list = groups.get(provider) ?? [];
    list.push(model);
    groups.set(provider, list);
  }
  return [...groups.entries()].map(([provider, options]) => ({ provider, options }));
}

/** `*` 通配，大小写不敏感（与插件一致） */
export function globMatches(pattern: string, value: string): boolean {
  const escaped = pattern
    .trim()
    .split('*')
    .map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&'))
    .join('.*');
  return new RegExp(`^${escaped}$`, 'i').test(value);
}

/** 这些模式在目录里命中了几个模型；空模式不命中任何（空列表在规则里表示全部，由调用方处理） */
export function countGlobMatches(patterns: string[], ids: string[]): number {
  const clean = patterns.map((item) => item.trim()).filter(Boolean);
  if (!clean.length) return 0;
  return ids.filter((id) => clean.some((pattern) => globMatches(pattern, id))).length;
}

export interface AgentPreset {
  label: string;
  /** 加进「客户端」条件的通配 */
  pattern: string;
  /** 「试一试」里用来模拟这个客户端的 User-Agent */
  sample: string;
}

export const AGENT_PRESETS: AgentPreset[] = [
  { label: 'Claude Code', pattern: 'claude-cli*', sample: 'claude-cli/2.1.0 (external, cli)' },
  { label: 'Codex CLI', pattern: 'codex*', sample: 'codex_cli_rs/0.46.0' },
  { label: 'OpenCode', pattern: 'opencode*', sample: 'opencode/1.0.0' },
  { label: 'Gemini CLI', pattern: 'GeminiCLI*', sample: 'GeminiCLI/0.9.0 (darwin; arm64)' },
  { label: 'OpenAI SDK', pattern: 'OpenAI/*', sample: 'OpenAI/Python 1.55.0' },
  { label: 'Anthropic SDK', pattern: 'Anthropic/*', sample: 'Anthropic/Python 0.40.0' },
];

export const PATH_SUGGESTIONS = ['/v1/chat/completions', '/v1/messages', '/v1beta/models/*'];

const PROTOCOL_VENDORS: Record<InjectionProtocol, string[]> = {
  openai: ['openai', 'gpt'],
  anthropic: ['anthropic', 'claude'],
  gemini: ['google', 'gemini'],
};

/**
 * 试一试里换协议时，目录里的模型要跟着换：当前模型不是这个协议的厂商的，就换成目录里第一个属于它的；
 * 手填的、目录里没有的模型名原样保留，找不到合适的也保留。
 */
export function modelForProtocol(
  models: ModelOption[],
  protocol: InjectionProtocol,
  current: string,
): string {
  const fits = (model: ModelOption) =>
    PROTOCOL_VENDORS[protocol].some(
      (hint) =>
        model.provider.toLowerCase().includes(hint) || model.id.toLowerCase().includes(hint),
    );
  const known = models.find((model) => model.id === current);
  if (!known || fits(known)) return current;
  return models.find(fits)?.id ?? current;
}

/** 试一试里各协议的默认请求路径 */
export function defaultPath(protocol: InjectionProtocol, model: string): string {
  if (protocol === 'anthropic') return '/v1/messages';
  if (protocol === 'gemini') return `/v1beta/models/${model || 'gemini-2.5-pro'}:generateContent`;
  return '/v1/chat/completions';
}

/** 合并结果里分段的颜色序号：客户端是 -1，规则按 id 在列表里的位置轮换，同一条规则在各处同色 */
export const SEGMENT_TONES = 6;

export function segmentTone(ruleIds: string[], ruleId: string | undefined): number {
  if (!ruleId) return -1;
  const index = ruleIds.indexOf(ruleId);
  return index < 0 ? 0 : index % SEGMENT_TONES;
}

/** 规则在合并结果里的 source 写法：`prompt-inject:<规则 id>` */
export function ruleIdOfSource(source: string): string {
  const at = source.indexOf(':');
  return at < 0 ? source : source.slice(at + 1);
}

/* ---------- 模板 ---------- */

export function templateProblems(
  draft: InjectionTemplateDraft,
  limits: InjectionLimits = DEFAULT_LIMITS,
): Record<string, string> {
  const problems: Record<string, string> = {};
  const name = draft.name.trim();
  if (!name) problems.name = t('请填写名称');
  else if (name.length > limits.maxNameChars) {
    problems.name = t('名称最多 {p0} 个字符', { p0: limits.maxNameChars });
  }
  if (draft.description.trim().length > MAX_DESCRIPTION_CHARS) {
    problems.description = t('描述最多 {p0} 个字符', { p0: MAX_DESCRIPTION_CHARS });
  }
  if (draft.tags.length > MAX_TAGS || draft.tags.some((tag) => tag.length > MAX_TAG_CHARS)) {
    problems.tags = t('最多 {p0} 个标签，每个不超过 {p1} 个字符', {
      p0: MAX_TAGS,
      p1: MAX_TAG_CHARS,
    });
  }
  if (!draft.text.trim()) problems.text = t('请填写模板正文');
  else if (byteLength(draft.text) > limits.maxRuleTextBytes) {
    problems.text = t('正文最多 {p0} 字节（现在 {p1}）', {
      p0: limits.maxRuleTextBytes.toLocaleString('en-US'),
      p1: byteLength(draft.text).toLocaleString('en-US'),
    });
  }
  return problems;
}

/* ---------- 导入与导出 ---------- */

export const EXPORT_FORMAT = 'starry-prompt-injection';
export const EXPORT_VERSION = 2;

export interface ExportTemplate {
  id: string;
  name: string;
  description: string;
  tags: string[];
  text: string;
}

export interface ExportFile {
  format: string;
  version: number;
  exportedAt: string;
  rules: InjectionRule[];
  templates: ExportTemplate[];
}

export function buildExportFile(
  rules: InjectionRule[],
  templates: ExportTemplate[] = [],
  now: Date = new Date(),
): ExportFile {
  return {
    format: EXPORT_FORMAT,
    version: EXPORT_VERSION,
    exportedAt: now.toISOString(),
    rules: rules.map(cleanRule),
    templates,
  };
}

export function exportFileName(now: Date = new Date()): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  return `prompt-injection-rules-${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}-${pad(now.getHours())}${pad(now.getMinutes())}.json`;
}

export interface ImportedRule {
  rule: InjectionRule;
  /** 校验没过的字段；空表示可以导入 */
  problems: Record<string, string>;
}

export interface ImportPlan {
  rules: ImportedRule[];
  templates: ExportTemplate[];
  /** 文件整体的问题（读不出来、格式不对）和被丢掉的条目 */
  errors: string[];
}

function importedTemplate(raw: unknown): ExportTemplate | null {
  if (!raw || typeof raw !== 'object') return null;
  const source = raw as Record<string, unknown>;
  const id = text(source.id).trim();
  if (!TEMPLATE_ID_PATTERN.test(id) || !text(source.name).trim() || !text(source.text).trim()) {
    return null;
  }
  return {
    id,
    name: text(source.name).trim(),
    description: text(source.description).trim(),
    tags: stringList(source.tags),
    text: text(source.text),
  };
}

/** 一个导入文件里最多读多少条规则、多少个模板：插件最多收 50 条，再多的不是正常的文件，也不该让页面卡住 */
export const MAX_IMPORT_RULES = 200;
export const MAX_IMPORT_TEMPLATES = 100;

/** 读导入文件：可以是导出的整份文件，也可以是一个规则数组；逐条规范化并校验，不改任何东西 */
export function parseImportFile(
  fileText: string,
  limits: InjectionLimits = DEFAULT_LIMITS,
  templateIds: readonly string[] | null = null,
): ImportPlan {
  const plan: ImportPlan = { rules: [], templates: [], errors: [] };
  let parsed: unknown;
  try {
    parsed = JSON.parse(fileText);
  } catch {
    plan.errors.push(t('文件不是有效的 JSON'));
    return plan;
  }
  let rules: unknown[] = [];
  let templates: unknown[] = [];
  if (Array.isArray(parsed)) {
    rules = parsed;
  } else if (parsed && typeof parsed === 'object') {
    const file = parsed as Record<string, unknown>;
    if (file.format !== undefined && file.format !== EXPORT_FORMAT) {
      plan.errors.push(t('这不是提示词注入导出的文件'));
      return plan;
    }
    if (Array.isArray(file.rules)) rules = file.rules;
    if (Array.isArray(file.templates)) templates = file.templates;
  }
  if (!rules.length) {
    plan.errors.push(t('文件里没有规则'));
    return plan;
  }
  if (rules.length > MAX_IMPORT_RULES) {
    plan.errors.push(t('文件里的规则太多，最多 {p0} 条', { p0: MAX_IMPORT_RULES }));
    return plan;
  }
  if (templates.length > MAX_IMPORT_TEMPLATES) {
    plan.errors.push(t('文件里的模板太多，最多 {p0} 个', { p0: MAX_IMPORT_TEMPLATES }));
    return plan;
  }
  const knownTemplateIds = [
    ...(templateIds ?? []),
    ...templates.map((item) => importedTemplate(item)?.id ?? '').filter(Boolean),
  ];
  rules.forEach((raw, index) => {
    if (!raw || typeof raw !== 'object') {
      plan.errors.push(t('第 {p0} 条不是规则，已跳过', { p0: index + 1 }));
      return;
    }
    const rule = normalizeRule(raw);
    if (rule.id && !RULE_ID_PATTERN.test(rule.id)) rule.id = '';
    plan.rules.push({
      rule,
      problems: ruleProblems(rule, limits, templateIds ? knownTemplateIds : null),
    });
  });
  for (const [index, raw] of templates.entries()) {
    const template = importedTemplate(raw);
    if (template) plan.templates.push(template);
    else plan.errors.push(t('第 {p0} 个模板不完整，已跳过', { p0: index + 1 }));
  }
  return plan;
}

/* ---------- 插件返回内容的整理 ---------- */

function count(value: unknown): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : 0;
}

function emptyStats(): InjectionRuleStats {
  return { hits: 0, applied: 0, skipped: 0, bytes: 0, lastAt: '', skippedBy: {} };
}

/** 列表里的一条规则：规则本身的字段补齐默认值，再带上插件算好的大小、问题和统计 */
export function normalizeSummary(raw: unknown, index: number): InjectionRuleSummary {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const rule = normalizeRule(source);
  const stats = (source.stats && typeof source.stats === 'object' ? source.stats : {}) as Record<
    string,
    unknown
  >;
  const skippedBy: Record<string, number> = {};
  if (stats.skippedBy && typeof stats.skippedBy === 'object') {
    for (const [reason, value] of Object.entries(stats.skippedBy)) skippedBy[reason] = count(value);
  }
  return {
    ...rule,
    content: { kind: rule.content.kind, templateId: rule.content.templateId },
    index: typeof source.index === 'number' ? source.index : index,
    templateName: text(source.templateName),
    bytes: count(source.bytes),
    tokens: count(source.tokens),
    problems: stringList(source.problems),
    stats: {
      ...emptyStats(),
      hits: count(stats.hits),
      applied: count(stats.applied),
      skipped: count(stats.skipped),
      bytes: count(stats.bytes),
      lastAt: text(stats.lastAt),
      skippedBy,
    },
  };
}

/** 启用且没有问题的规则数，即真正会生效的 */
export function enabledRuleCount(rules: InjectionRuleSummary[]): number {
  return rules.filter((rule) => rule.enabled && rule.problems.length === 0).length;
}

/* ---------- 整份状态 ---------- */

function templateSummary(raw: unknown): InjectionTemplateSummary {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const number = (value: unknown) =>
    typeof value === 'number' && Number.isFinite(value) ? value : 0;
  const str = (value: unknown) => (typeof value === 'string' ? value : '');
  return {
    id: str(source.id),
    name: str(source.name),
    description: str(source.description),
    tags: Array.isArray(source.tags) ? source.tags.filter((tag) => typeof tag === 'string') : [],
    bytes: number(source.bytes),
    tokens: number(source.tokens),
    builtin: source.builtin === true,
    overridden: source.overridden === true,
    locked: source.locked === true,
    usedBy: number(source.usedBy),
  };
}

/** 插件返回的状态补齐缺省值，页面其余部分就不用到处判空 */
export function normalizeState(raw: unknown): InjectionState {
  const source = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>;
  const number = (value: unknown) =>
    typeof value === 'number' && Number.isFinite(value) ? value : 0;
  const object = (value: unknown) =>
    (value && typeof value === 'object' ? value : {}) as Record<string, unknown>;
  const host = object(source.host);
  const limits = object(source.limits);
  const totals = object(source.totals);
  const str = (value: unknown) => (typeof value === 'string' ? value : '');
  return {
    now: str(source.now),
    version: str(source.version),
    status: (['injecting', 'standby', 'disabled', 'unavailable'].includes(str(source.status))
      ? source.status
      : 'standby') as InjectionState['status'],
    statusReason: str(source.statusReason),
    enabled: source.enabled !== false,
    timezone: str(source.timezone),
    host: {
      registered: host.registered === true,
      extended: host.extended !== false,
      preview: host.preview === true,
      enabled: host.enabled !== false,
      maxBytes: number(host.maxBytes),
      error: str(host.error),
    },
    limits: {
      maxRules: number(limits.maxRules) || DEFAULT_LIMITS.maxRules,
      maxRuleTextBytes: number(limits.maxRuleTextBytes) || DEFAULT_LIMITS.maxRuleTextBytes,
      maxListItems: number(limits.maxListItems) || DEFAULT_LIMITS.maxListItems,
      maxNameChars: number(limits.maxNameChars) || DEFAULT_LIMITS.maxNameChars,
    },
    variables: Array.isArray(source.variables)
      ? (source.variables as InjectionState['variables']).filter((item) => item && item.name)
      : [],
    rules: Array.isArray(source.rules)
      ? (source.rules as unknown[]).map((rule, index) => normalizeSummary(rule, index))
      : [],
    templates: Array.isArray(source.templates)
      ? (source.templates as unknown[]).map(templateSummary)
      : [],
    totals: {
      requests: number(totals.requests),
      matched: number(totals.matched),
      applied: number(totals.applied),
      skipped: number(totals.skipped),
      bytes: number(totals.bytes),
      lastAt: str(totals.lastAt),
      since: str(totals.since),
    },
    warnings: Array.isArray(source.warnings)
      ? source.warnings.filter((w) => typeof w === 'string')
      : [],
  };
}
