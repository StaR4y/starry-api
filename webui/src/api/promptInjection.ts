import { pluginsApi } from '@/api/plugins';

/**
 * 提示词注入插件（prompt-inject）的面板协议。线格式见 .claude/worktrees/notes/prompt-inject-v2-contract.md：
 * 通过 POST /admin/plugin-modules/{pluginId}/rpc 调用插件在 settings.json 里声明的命令，入参和返回值都是 JSON 对象。
 * 预期内的失败（校验不通过、找不到规则）不是 HTTP 错误，而是 `{ ok: false, code, message, field? }`，
 * 由调用方按 `field` 落到表单项上；HTTP 错误（插件没启动、命令不在白名单、插件抛异常）由全局拦截器提示。
 */

export type InjectionProtocol = 'openai' | 'anthropic' | 'gemini';
/** 文本加到哪里：系统提示词，或第一条 / 最后一条用户消息 */
export type InjectionPlace = 'system' | 'first-user' | 'last-user';
/** 加在那段文本的前面、后面，或（只有系统提示词）整个换掉 */
export type InjectionMode = 'before' | 'after' | 'replace';
export type InjectionStreaming = 'any' | 'only' | 'never';
export type InjectionTools = 'any' | 'with' | 'without';
export type InjectionSystem = 'any' | 'absent' | 'present';
export type InjectionContentKind = 'template' | 'text';

export interface InjectionContent {
  kind: InjectionContentKind;
  templateId: string;
  text: string;
}

export interface InjectionMatch {
  protocols: InjectionProtocol[];
  models: string[];
  excludeModels: string[];
  keys: string[];
  excludeKeys: string[];
  agents: string[];
  paths: string[];
  streaming: InjectionStreaming;
  tools: InjectionTools;
  system: InjectionSystem;
}

export interface InjectionSchedule {
  enabled: boolean;
  /** 1..7，周一为 1；空表示每天 */
  days: number[];
  /** "HH:mm"；都空表示全天，from 晚于 to 表示跨午夜 */
  from: string;
  to: string;
  /** "yyyy-MM-ddTHH:mm"，按设置里的时区解释；空表示不限 */
  startAt: string;
  endAt: string;
}

/** 一条注入规则；规则的先后顺序就是应用顺序 */
export interface InjectionRule {
  id: string;
  name: string;
  note: string;
  enabled: boolean;
  stopOnMatch: boolean;
  content: InjectionContent;
  place: InjectionPlace;
  mode: InjectionMode;
  match: InjectionMatch;
  schedule: InjectionSchedule;
  /** 1..100 */
  rollout: number;
  skipIfContains: string;
}

export interface InjectionRuleStats {
  hits: number;
  applied: number;
  skipped: number;
  bytes: number;
  lastAt: string;
  skippedBy: Record<string, number>;
}

/** 列表里的规则：没有正文，多了模板名、大小、估算 token、问题和统计 */
export interface InjectionRuleSummary extends Omit<InjectionRule, 'content'> {
  content: Pick<InjectionContent, 'kind' | 'templateId'>;
  index: number;
  templateName: string;
  bytes: number;
  tokens: number;
  /** 非空表示这条规则不会生效 */
  problems: string[];
  stats: InjectionRuleStats;
}

export interface InjectionTemplateSummary {
  id: string;
  name: string;
  description: string;
  tags: string[];
  bytes: number;
  tokens: number;
  builtin: boolean;
  overridden: boolean;
  locked: boolean;
  usedBy: number;
}

export interface InjectionTemplate extends InjectionTemplateSummary {
  text: string;
  /** 正文太大或模板只读时，text 只是开头一段 */
  truncated: boolean;
}

/** 保存模板时交给插件的内容 */
export interface InjectionTemplateDraft {
  id?: string;
  name: string;
  description: string;
  tags: string[];
  text: string;
}

export type InjectionStatus = 'injecting' | 'standby' | 'disabled' | 'unavailable';

export interface InjectionHost {
  registered: boolean;
  extended: boolean;
  preview: boolean;
  enabled: boolean;
  maxBytes: number;
  error: string;
}

export interface InjectionLimits {
  maxRules: number;
  maxRuleTextBytes: number;
  maxListItems: number;
  maxNameChars: number;
}

export interface InjectionVariable {
  name: string;
  description: string;
}

export interface InjectionTotals {
  requests: number;
  matched: number;
  applied: number;
  skipped: number;
  bytes: number;
  lastAt: string;
  since: string;
}

export interface InjectionState {
  now: string;
  version: string;
  status: InjectionStatus;
  statusReason: string;
  enabled: boolean;
  timezone: string;
  host: InjectionHost;
  limits: InjectionLimits;
  variables: InjectionVariable[];
  rules: InjectionRuleSummary[];
  templates: InjectionTemplateSummary[];
  totals: InjectionTotals;
  warnings: string[];
}

/* ---------- 试一试 ---------- */

export interface SimulateRequest {
  protocol: InjectionProtocol;
  model: string;
  keyId: string;
  userAgent: string;
  path: string;
  streaming: boolean;
  hasTools: boolean;
  system: string;
  user: string;
  /** yyyy-MM-ddTHH:mm，用来试时间窗口；空表示现在 */
  at: string;
}

export interface SimulateRuleVerdict {
  id: string;
  name: string;
  matched: boolean;
  /** 没匹配的原因码；匹配时为空 */
  reason: string;
  reasonText: string;
  /** 宿主是否真的把这段加进去了；没匹配或宿主没有预览服务时为 false */
  hostApplied: boolean;
  /** 宿主跳过它的原因码 */
  hostReason: string;
}

export interface SimulateSegment {
  /** 客户端原文为空串，否则是 `prompt-inject:<规则 id>` */
  source: string;
  label: string;
  ruleId?: string;
  text: string;
  bytes: number;
  truncated: boolean;
}

export interface SimulateResult {
  target: {
    protocol: InjectionProtocol;
    model: string;
    keyId: string;
    userAgent: string;
    path: string;
    streaming: boolean;
    hasTools: boolean;
    hasSystem: boolean;
  };
  rules: SimulateRuleVerdict[];
  /** false 表示宿主没有预览服务，只有规则判定，没有合并结果 */
  hostMerge: boolean;
  system: SimulateSegment[];
  user: SimulateSegment[];
  injectedBytes: number;
  injectedTokens: number;
  note: string;
}

/* ---------- 活动 ---------- */

export interface InjectionEventRule {
  id: string;
  name: string;
  applied: boolean;
  reason: string;
  bytes: number;
}

export interface InjectionEvent {
  seq: number;
  at: string;
  protocol: InjectionProtocol;
  model: string;
  keyId: string;
  agent: string;
  streaming: boolean;
  hasTools: boolean;
  hasSystem: boolean;
  bytes: number;
  rules: InjectionEventRule[];
}

/* ---------- RPC ---------- */

export interface RpcFailure {
  ok: false;
  /** invalid | not-found | conflict | unsupported */
  code: string;
  message: string;
  /** 出问题的字段，如 name、content.text、match.models、mode */
  field?: string;
}

export type RpcResult<T = unknown> = (T & { ok: true }) | RpcFailure;

export function isFailure<T>(result: RpcResult<T>): result is RpcFailure {
  return result.ok === false;
}

export interface InjectionClient {
  state(): Promise<RpcResult<InjectionState>>;
  /** revision：这一版规则的指纹，保存时带回去，插件就能发现期间有没有人改过或删掉它 */
  getRule(id: string): Promise<RpcResult<{ rule: InjectionRule; revision?: string }>>;
  saveRule(
    rule: InjectionRule,
    insertAt?: number,
    ifRevision?: string,
  ): Promise<RpcResult<{ rule: InjectionRule; revision?: string }>>;
  deleteRule(id: string): Promise<RpcResult>;
  toggleRule(id: string, enabled: boolean): Promise<RpcResult<{ enabled: boolean }>>;
  orderRules(ids: string[]): Promise<RpcResult>;
  saveSettings(
    change: Partial<{ enabled: boolean; timezone: string }>,
  ): Promise<RpcResult<{ enabled: boolean; timezone: string }>>;
  listTemplates(): Promise<RpcResult<{ templates: InjectionTemplateSummary[] }>>;
  getTemplate(id: string): Promise<RpcResult<{ template: InjectionTemplate }>>;
  saveTemplate(
    template: InjectionTemplateDraft,
  ): Promise<RpcResult<{ template: InjectionTemplateSummary }>>;
  deleteTemplate(id: string): Promise<RpcResult>;
  resetTemplate(id: string): Promise<RpcResult>;
  simulate(request: SimulateRequest): Promise<RpcResult<SimulateResult>>;
  activity(limit?: number): Promise<RpcResult<{ events: InjectionEvent[]; lastSeq: number }>>;
  resetStats(): Promise<RpcResult>;
}

/** 绑定到某个插件 id 的客户端；每个方法对应契约里的一条命令 */
export function injectionClient(pluginId: string): InjectionClient {
  const call = <T>(command: string, payload?: unknown) =>
    pluginsApi.moduleRpc<RpcResult<T>>(pluginId, command, payload);
  return {
    state: () => call<InjectionState>('panel.state'),
    getRule: (id) => call('rule.get', { id }),
    saveRule: (rule, insertAt, ifRevision) => call('rule.save', { rule, insertAt, ifRevision }),
    deleteRule: (id) => call('rule.delete', { id }),
    toggleRule: (id, enabled) => call('rule.toggle', { id, enabled }),
    orderRules: (ids) => call('rule.order', { ids }),
    saveSettings: (change) => call('settings.save', change),
    listTemplates: () => call('template.list'),
    getTemplate: (id) => call('template.get', { id }),
    saveTemplate: (template) => call('template.save', { template }),
    deleteTemplate: (id) => call('template.delete', { id }),
    resetTemplate: (id) => call('template.reset', { id }),
    simulate: (request) => call('simulate', request),
    activity: (limit) => call('activity', { limit }),
    resetStats: () => call('stats.reset'),
  };
}
