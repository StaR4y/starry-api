import assert from 'node:assert/strict';
import path from 'node:path';
import { test } from 'node:test';
import { build } from 'esbuild';
import { JSDOM } from 'jsdom';

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'https://test.example' });
globalThis.window = dom.window;
globalThis.document = dom.window.document;
globalThis.localStorage = dom.window.localStorage;
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });
// 面板的纯逻辑在内存里打包（它经 `@` 别名引用 i18n 和格式化工具）。
const compiled = await build({
  stdin: {
    contents: `export * from './src/views/settings/plugin-panels/prompt-injection/promptInjectionMeta'; export { setLocale } from './src/i18n';`,
    resolveDir: process.cwd(),
    loader: 'ts',
  },
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  alias: { '@': path.resolve('src') },
});
const meta = await import(
  `data:text/javascript;base64,${Buffer.from(compiled.outputFiles[0].text).toString('base64')}`
);
const {
  setLocale,
  DEFAULT_LIMITS,
  byteLength,
  estimateTokens,
  formatBytes,
  formatTokens,
  formatPercent,
  relativeTime,
  daysLabel,
  weekdayLabel,
  scheduleText,
  placementKey,
  placementLabel,
  placementsOf,
  PLACEMENTS,
  emptyRule,
  ruleFromTemplate,
  normalizeRule,
  cloneRule,
  cleanRule,
  ruleSignature,
  ruleProblems,
  tabOfField,
  problemCounts,
  scopeClauses,
  ruleSentence,
  ruleChips,
  skipReasonLabel,
  missReasonLabel,
  ruleStatLines,
  modelGroups,
  modelForProtocol,
  globMatches,
  countGlobMatches,
  defaultPath,
  segmentTone,
  ruleIdOfSource,
  templateProblems,
  buildExportFile,
  exportFileName,
  parseImportFile,
  MAX_IMPORT_RULES,
  MAX_IMPORT_TEMPLATES,
  normalizeSummary,
  normalizeState,
  enabledRuleCount,
  timezoneChoices,
  isKnownTimezone,
  defaultVariables,
  EXPORT_FORMAT,
} = meta;

function summaryOf(overrides = {}) {
  const rule = normalizeRule({
    id: 'r1',
    name: '默认',
    content: { kind: 'template', templateId: 'reply-zh' },
    ...overrides,
  });
  return {
    ...rule,
    content: { kind: rule.content.kind, templateId: rule.content.templateId },
    index: 0,
    templateName: '始终用中文回答',
    bytes: 2048,
    tokens: 700,
    problems: [],
    stats: { hits: 12, applied: 10, skipped: 2, bytes: 4096, lastAt: '', skippedBy: { budget: 2 } },
    ...overrides,
  };
}

test('size and token estimates follow the contract formula', () => {
  setLocale('zh-CN');
  assert.equal(byteLength('abc'), 3);
  assert.equal(byteLength('你好'), 6);
  assert.equal(byteLength('😀'), 4);
  assert.equal(estimateTokens(''), 0);
  assert.equal(estimateTokens('abcd'), 1);
  assert.equal(estimateTokens('abcde'), 2);
  assert.equal(estimateTokens('你好'), 3); // ceil(2 * 1.2)
  assert.equal(estimateTokens('ab你'), 2); // ceil(0.5 + 1.2)
  assert.equal(formatBytes(0), '0 B');
  assert.equal(formatBytes(1023), '1023 B');
  assert.equal(formatBytes(1024), '1.0 KiB');
  assert.equal(formatBytes(35380), '34.6 KiB');
  assert.equal(formatBytes(102_400), '100 KiB');
  assert.equal(formatBytes(1024 * 1024), '1.0 MiB');
  assert.equal(formatBytes(442_300 * 1024), '432 MiB');
  assert.equal(formatBytes(3 * 1024 ** 3), '3.0 GiB');
  assert.equal(formatBytes(-1), '—');
  assert.equal(formatTokens(320), '约 320 tokens');
  assert.equal(formatTokens(9300), '约 9.3k tokens');
  assert.equal(formatTokens(12_400), '约 12k tokens');
  assert.equal(formatPercent(1, 4), '25%');
  assert.equal(formatPercent(1, 30), '3.3%');
  assert.equal(formatPercent(0, 10), '0%');
  assert.equal(formatPercent(3, 0), '—');
});

test('relative time buckets and the English locale', () => {
  setLocale('zh-CN');
  const now = Date.parse('2026-11-10T12:00:00Z');
  assert.equal(relativeTime('', now), '—');
  assert.equal(relativeTime('not a date', now), '—');
  assert.equal(relativeTime('2026-11-10T11:59:40Z', now), '刚刚');
  assert.equal(relativeTime('2026-11-10T11:55:00Z', now), '5 分钟前');
  assert.equal(relativeTime('2026-11-10T09:00:00Z', now), '3 小时前');
  assert.equal(relativeTime('2026-11-08T12:00:00Z', now), '2 天前');
  setLocale('en-US');
  assert.equal(relativeTime('2026-11-10T11:55:00Z', now), '5 min ago');
  setLocale('zh-CN');
});

test('placement options cover every valid place and mode, and a user message is never replaced', () => {
  setLocale('zh-CN');
  assert.deepEqual(
    PLACEMENTS.map((option) => option.key),
    [
      'system:after',
      'system:before',
      'system:replace',
      'first-user:before',
      'first-user:after',
      'last-user:before',
      'last-user:after',
    ],
  );
  assert.equal(
    PLACEMENTS.some((option) => option.place !== 'system' && option.mode === 'replace'),
    false,
  );
  assert.equal(placementsOf('system').length, 3);
  assert.equal(placementsOf('first-user').length, 2);
  assert.equal(placementKey('last-user', 'after'), 'last-user:after');
  assert.equal(placementLabel('system', 'after'), '系统提示词 · 末尾');
  assert.equal(placementLabel('system', 'replace'), '系统提示词 · 替换');
  assert.equal(placementLabel('first-user', 'before'), '第一条用户消息 · 前面');
  assert.equal(placementLabel('last-user', 'after'), '最后一条用户消息 · 后面');
  setLocale('en-US');
  assert.equal(placementLabel('system', 'before'), 'System prompt · Start');
  assert.equal(placementLabel('last-user', 'after'), 'Last user message · After');
  setLocale('zh-CN');
  // 带副作用的选项都写了说明
  for (const option of PLACEMENTS.filter(
    (item) => item.place === 'last-user' || item.mode === 'replace',
  )) {
    assert.ok(option.caution?.(), option.key);
  }
});

test('a new rule starts as custom text appended to the system prompt for every request', () => {
  const rule = emptyRule();
  assert.equal(rule.id, '');
  assert.equal(rule.enabled, true);
  assert.equal(rule.place, 'system');
  assert.equal(rule.mode, 'after');
  assert.equal(rule.content.kind, 'text');
  assert.deepEqual(rule.match.protocols, []);
  assert.equal(rule.match.streaming, 'any');
  assert.equal(rule.schedule.enabled, false);
  assert.equal(rule.rollout, 100);
  // 每次都是新对象
  assert.notEqual(emptyRule().match, rule.match);
  const fromTemplate = ruleFromTemplate({ id: 'reply-zh', name: '始终用中文回答' });
  assert.equal(fromTemplate.name, '始终用中文回答');
  assert.deepEqual(fromTemplate.content, { kind: 'template', templateId: 'reply-zh', text: '' });
});

test('normalizing fills missing fields and falls back on unknown enumerations', () => {
  const rule = normalizeRule({
    id: ' abc ',
    name: 'x',
    place: 'nowhere',
    mode: 'sideways',
    match: {
      protocols: ['openai', 'cohere', 7],
      models: [' gpt-* ', '', 'gpt-*', 3],
      streaming: 'sometimes',
      tools: 'with',
    },
    schedule: { enabled: true, days: [3, 1, 3, 'x', 9.5], from: '09:00' },
    rollout: 'half',
  });
  assert.equal(rule.id, 'abc');
  assert.equal(rule.place, 'system');
  assert.equal(rule.mode, 'after');
  assert.deepEqual(rule.match.protocols, ['openai']);
  assert.deepEqual(rule.match.models, ['gpt-*']);
  assert.equal(rule.match.streaming, 'any');
  assert.equal(rule.match.tools, 'with');
  assert.deepEqual(rule.schedule.days, [1, 3]);
  assert.equal(rule.schedule.from, '09:00');
  assert.equal(rule.schedule.to, '');
  assert.equal(rule.rollout, 100);
  assert.equal(rule.enabled, true);
  assert.equal(normalizeRule(null).content.kind, 'text');
  assert.equal(normalizeRule({ enabled: false }).enabled, false);
});

test('cleaning a rule drops what the chosen source does not use and keeps user messages from being replaced', () => {
  const template = cleanRule({
    ...emptyRule(),
    name: '  规则  ',
    note: ' 备注 ',
    skipIfContains: ' 标记 ',
    content: { kind: 'template', templateId: 'reply-zh', text: 'stale text' },
    place: 'last-user',
    mode: 'replace',
    rollout: 250.4,
  });
  assert.equal(template.name, '规则');
  assert.equal(template.note, '备注');
  assert.equal(template.skipIfContains, '标记');
  assert.equal(template.content.text, '');
  assert.equal(template.mode, 'after');
  assert.equal(template.rollout, 100);
  const text = cleanRule({
    ...emptyRule(),
    name: 'a',
    content: { kind: 'text', templateId: 'leftover', text: 'hi' },
    rollout: 0,
  });
  assert.equal(text.content.templateId, '');
  assert.equal(text.rollout, 1);
  // 系统提示词可以替换
  assert.equal(cleanRule({ ...emptyRule(), place: 'system', mode: 'replace' }).mode, 'replace');
  // 签名只看会发给插件的内容
  const base = { ...emptyRule(), name: 'a', content: { kind: 'text', templateId: '', text: 'hi' } };
  assert.equal(ruleSignature(base), ruleSignature({ ...base, name: ' a ' }));
  assert.notEqual(ruleSignature(base), ruleSignature({ ...base, enabled: false }));
});

test('duplicating makes a new rule whose name stays inside the limit', () => {
  setLocale('zh-CN');
  const original = {
    ...emptyRule(),
    id: 'r1',
    name: '默认提示词',
    content: { kind: 'text', templateId: '', text: 'hi' },
  };
  const copy = cloneRule(original);
  assert.equal(copy.id, '');
  assert.equal(copy.name, '默认提示词（副本）');
  assert.notEqual(copy.match, original.match);
  const long = cloneRule({ ...original, name: '长'.repeat(60) });
  assert.equal(long.name.length, 60);
  assert.ok(long.name.endsWith('（副本）'));
  setLocale('en-US');
  assert.equal(cloneRule(original).name, '默认提示词 (copy)');
  setLocale('zh-CN');
});

test('validation reports the field the server would reject, with the same limits', () => {
  setLocale('zh-CN');
  const blank = ruleProblems(emptyRule());
  assert.deepEqual(Object.keys(blank).sort(), ['content.text', 'name']);

  const ok = {
    ...emptyRule(),
    name: '规则',
    content: { kind: 'text', templateId: '', text: '请用中文回答' },
  };
  assert.deepEqual(ruleProblems(ok), {});

  assert.ok(ruleProblems({ ...ok, name: '长'.repeat(61) }).name);
  assert.ok(ruleProblems({ ...ok, note: 'n'.repeat(201) }).note);
  // 文本按字节算：40,000 字节正好可以，多一个字节不行
  assert.deepEqual(
    ruleProblems({ ...ok, content: { kind: 'text', templateId: '', text: 'a'.repeat(40_000) } }),
    {},
  );
  assert.ok(
    ruleProblems({ ...ok, content: { kind: 'text', templateId: '', text: 'a'.repeat(40_001) } })[
      'content.text'
    ],
  );
  assert.ok(
    ruleProblems({ ...ok, content: { kind: 'text', templateId: '', text: '你'.repeat(13_334) } })[
      'content.text'
    ],
  );

  const template = { ...ok, content: { kind: 'template', templateId: '', text: '' } };
  assert.ok(ruleProblems(template)['content.templateId']);
  const picked = { ...ok, content: { kind: 'template', templateId: 'gone', text: '' } };
  assert.deepEqual(ruleProblems(picked), {});
  assert.ok(ruleProblems(picked, DEFAULT_LIMITS, ['reply-zh'])['content.templateId']);
  assert.deepEqual(ruleProblems(picked, DEFAULT_LIMITS, ['gone']), {});

  assert.ok(ruleProblems({ ...ok, place: 'first-user', mode: 'replace' }).mode);
  assert.deepEqual(ruleProblems({ ...ok, place: 'system', mode: 'replace' }), {});

  const many = Array.from({ length: 51 }, (_, index) => `m${index}`);
  assert.ok(ruleProblems({ ...ok, match: { ...ok.match, models: many } })['match.models']);
  assert.ok(
    ruleProblems({ ...ok, match: { ...ok.match, paths: ['/'.repeat(121)] } })['match.paths'],
  );
  assert.ok(ruleProblems({ ...ok, skipIfContains: 'm'.repeat(201) }).skipIfContains);
  assert.ok(ruleProblems({ ...ok, rollout: 0 }).rollout);
  assert.ok(ruleProblems({ ...ok, rollout: 101 }).rollout);
});

test('schedule validation only applies while the schedule is on', () => {
  setLocale('zh-CN');
  const base = {
    ...emptyRule(),
    name: '规则',
    content: { kind: 'text', templateId: '', text: 'x' },
  };
  const schedule = (change) => ({
    ...base,
    schedule: { ...base.schedule, enabled: true, ...change },
  });
  assert.deepEqual(
    ruleProblems({ ...base, schedule: { ...base.schedule, from: '25:99', to: '' } }),
    {},
  );
  assert.deepEqual(ruleProblems(schedule({})), {});
  assert.ok(ruleProblems(schedule({ from: '09:00' }))['schedule.to']);
  assert.ok(ruleProblems(schedule({ to: '18:00' }))['schedule.from']);
  assert.ok(ruleProblems(schedule({ from: '9:00', to: '18:00' }))['schedule.from']);
  assert.ok(ruleProblems(schedule({ from: '09:00', to: '09:00' }))['schedule.to']);
  assert.deepEqual(ruleProblems(schedule({ from: '22:00', to: '06:00' })), {});
  assert.ok(ruleProblems(schedule({ startAt: '2026-11-10 08:00' }))['schedule.startAt']);
  assert.ok(
    ruleProblems(schedule({ startAt: '2026-11-10T08:00', endAt: '2026-11-10T08:00' }))[
      'schedule.endAt'
    ],
  );
  assert.deepEqual(
    ruleProblems(schedule({ startAt: '2026-11-10T08:00', endAt: '2026-11-11T08:00' })),
    {},
  );
  assert.ok(ruleProblems(schedule({ days: [0] }))['schedule.days']);
});

test('fields map to the editor page that shows them', () => {
  assert.equal(tabOfField('name'), 'content');
  assert.equal(tabOfField('content.text'), 'content');
  assert.equal(tabOfField(undefined), 'content');
  assert.equal(tabOfField('place'), 'place');
  assert.equal(tabOfField('mode'), 'place');
  assert.equal(tabOfField('match.models'), 'scope');
  assert.equal(tabOfField('schedule.from'), 'schedule');
  assert.equal(tabOfField('rollout'), 'schedule');
  assert.equal(tabOfField('skipIfContains'), 'advanced');
  assert.deepEqual(
    problemCounts({ name: 'a', 'match.models': 'b', 'match.keys': 'c', rollout: 'd' }),
    {
      content: 1,
      place: 0,
      scope: 2,
      schedule: 1,
      advanced: 0,
    },
  );
});

test('day, time-window and schedule wording', () => {
  setLocale('zh-CN');
  assert.equal(weekdayLabel(1), '周一');
  assert.equal(weekdayLabel(7), '周日');
  assert.equal(daysLabel([]), '每天');
  assert.equal(daysLabel([1, 2, 3, 4, 5, 6, 7]), '每天');
  assert.equal(daysLabel([5, 4, 3, 2, 1]), '工作日');
  assert.equal(daysLabel([7, 6]), '周末');
  assert.equal(daysLabel([3, 1]), '周一、周三');
  const off = { enabled: false, days: [1], from: '09:00', to: '18:00', startAt: '', endAt: '' };
  assert.equal(scheduleText(off), '');
  assert.equal(scheduleText({ ...off, enabled: true }), '周一 09:00–18:00');
  assert.equal(scheduleText({ ...off, enabled: true, days: [] }), '09:00–18:00');
  assert.equal(
    scheduleText({ ...off, enabled: true, days: [1, 2, 3, 4, 5] }),
    '工作日 09:00–18:00',
  );
  assert.equal(
    scheduleText({
      enabled: true,
      days: [],
      from: '',
      to: '',
      startAt: '2026-11-01T08:00',
      endAt: '',
    }),
    '每天 2026-11-01 08:00 起',
  );
  assert.equal(
    scheduleText({
      enabled: true,
      days: [],
      from: '',
      to: '',
      startAt: '2026-11-01T08:00',
      endAt: '2026-11-30T08:00',
    }),
    '每天 2026-11-01 08:00 至 2026-11-30 08:00',
  );
  setLocale('en-US');
  assert.equal(daysLabel([1, 2, 3, 4, 5]), 'Weekdays');
  assert.equal(daysLabel([3, 1]), 'Monday, Wednesday');
  setLocale('zh-CN');
});

test('scope clauses list only the conditions that are set', () => {
  setLocale('zh-CN');
  const rule = emptyRule();
  assert.deepEqual(scopeClauses(rule.match, rule.schedule, rule.rollout), []);
  const match = {
    ...rule.match,
    protocols: ['openai', 'anthropic'],
    models: ['gpt-*', 'claude-*', 'o1-*', 'o3-*'],
    excludeModels: ['gpt-4o-mini'],
    keys: ['k1'],
    excludeKeys: ['k8', 'k9'],
    agents: ['claude-cli*'],
    paths: ['/v1/messages'],
    streaming: 'never',
    tools: 'with',
    system: 'absent',
  };
  const clauses = scopeClauses(
    match,
    { ...rule.schedule, enabled: true, days: [1, 2, 3, 4, 5], from: '09:00', to: '18:00' },
    50,
    {
      keyName: (id) => (id === 'k1' ? '生产 Key' : id),
    },
  );
  assert.deepEqual(clauses, [
    'OpenAI、Anthropic 协议',
    '模型匹配 gpt-*、claude-*、o1-* 等 4 项',
    '排除模型 gpt-4o-mini',
    '来自 API Key 生产 Key',
    '排除 2 个 API Key',
    '客户端匹配 claude-cli*',
    '路径匹配 /v1/messages',
    '仅非流式',
    '仅带工具',
    '客户端没有 system',
    '工作日 09:00–18:00',
    '按 50% 灰度',
  ]);
  assert.deepEqual(scopeClauses({ ...rule.match, keys: ['a', 'b', 'c'] }, rule.schedule, 100), [
    '来自 3 个指定的 API Key',
  ]);
});

test('the summary sentence says what the rule does to which requests', () => {
  setLocale('zh-CN');
  const context = { templates: [{ id: 'reply-zh', name: '始终用中文回答', tokens: 40 }] };
  const rule = { ...emptyRule(), content: { kind: 'template', templateId: 'reply-zh', text: '' } };
  assert.equal(
    ruleSentence(rule, context),
    '这条规则会对所有请求，在系统提示词末尾追加模板「始终用中文回答」（约 40 tokens）。',
  );

  const narrow = {
    ...emptyRule(),
    place: 'first-user',
    mode: 'before',
    content: { kind: 'text', templateId: '', text: '你好你好' },
    match: { ...emptyRule().match, protocols: ['openai'], models: ['gpt-*'], streaming: 'never' },
  };
  assert.equal(
    ruleSentence(narrow, context),
    '这条规则会对符合「OpenAI 协议 · 模型匹配 gpt-* · 仅非流式」的请求，在第一条用户消息前加入自定义文本（约 5 tokens）。',
  );
  assert.ok(
    ruleSentence({ ...narrow, place: 'system', mode: 'replace' }, context).includes('用自定义文本'),
  );
  assert.ok(
    ruleSentence({ ...narrow, place: 'last-user', mode: 'after' }, context).includes(
      '在最后一条用户消息后追加',
    ),
  );
  assert.ok(
    ruleSentence(
      { ...rule, content: { kind: 'template', templateId: 'gone', text: '' } },
      context,
    ).includes('模板「gone」'),
  );

  setLocale('en-US');
  assert.equal(
    ruleSentence(rule, context),
    'For all requests, this rule will append template “始终用中文回答” (about 40 tokens) to the end of the system prompt.',
  );
  assert.equal(
    ruleSentence(narrow, context),
    'For requests matching [Protocol OpenAI · Model matches gpt-* · Non-streaming only], this rule will add custom text (about 5 tokens) before the first user message.',
  );
  setLocale('zh-CN');
});

test('rule chips group what, where, scope and conditions', () => {
  setLocale('zh-CN');
  const plain = ruleChips(summaryOf({ match: emptyRule().match }));
  assert.deepEqual(
    plain.where.map((chip) => chip.text),
    ['系统提示词 · 末尾'],
  );
  assert.deepEqual(
    plain.what.map((chip) => chip.text),
    ['模板 · 始终用中文回答', '2.0 KiB · 约 700 tokens'],
  );
  assert.deepEqual(
    plain.scope.map((chip) => chip.text),
    ['所有请求'],
  );
  assert.deepEqual(plain.when, []);

  const busy = ruleChips(
    summaryOf({
      mode: 'replace',
      stopOnMatch: true,
      skipIfContains: '标记',
      rollout: 30,
      match: {
        ...emptyRule().match,
        protocols: ['gemini'],
        keys: ['k1'],
        excludeKeys: ['k2'],
        streaming: 'only',
      },
      schedule: { enabled: true, days: [6, 7], from: '', to: '', startAt: '', endAt: '' },
    }),
    { keyName: (id) => `名称-${id}` },
  );
  assert.equal(busy.where[0].tone, 'warning');
  assert.deepEqual(
    busy.scope.map((chip) => chip.key),
    ['protocols', 'keys', 'excludeKeys', 'streaming'],
  );
  assert.equal(busy.scope[1].text, 'API Key 名称-k1');
  assert.deepEqual(
    busy.when.map((chip) => chip.key),
    ['schedule', 'rollout', 'stop', 'marker'],
  );
  assert.equal(busy.when[0].text, '周末');

  const missing = ruleChips(
    summaryOf({ templateName: '', bytes: 0, tokens: 0, problems: ['模板不存在'] }),
  );
  assert.equal(missing.what[0].tone, 'danger');
  assert.equal(missing.what.length, 1, 'a rule with no content has no size to show');
  const text = ruleChips(summaryOf({ content: { kind: 'text', templateId: '' } }));
  assert.equal(text.what[0].text, '自定义文本');
});

test('stat lines and reason wording', () => {
  setLocale('zh-CN');
  const now = Date.parse('2026-11-10T12:00:00Z');
  const lines = ruleStatLines(
    {
      hits: 1200,
      applied: 1100,
      skipped: 100,
      bytes: 5120,
      lastAt: '2026-11-10T11:55:00Z',
      skippedBy: { budget: 60, 'already-present': 40, empty: 0 },
    },
    now,
  );
  assert.deepEqual(
    lines.map((line) => [line.key, line.value]),
    [
      ['hits', '1,200'],
      ['applied', '1,100'],
      ['skipped', '100'],
      ['bytes', '5.0 KiB'],
      ['last', '5 分钟前'],
    ],
  );
  assert.equal(lines[2].tone, 'warning');
  assert.equal(lines[2].title, '超出宿主的字节预算 × 60\n目标文本里已经有标记 × 40');
  assert.equal(
    ruleStatLines({ hits: 0, applied: 0, skipped: 0, bytes: 0, lastAt: '', skippedBy: {} }, now)[2]
      .tone,
    undefined,
  );
  assert.equal(skipReasonLabel('budget'), '超出宿主的字节预算');
  assert.equal(skipReasonLabel('something-new'), 'something-new');
  // 宿主 v2 报告的 replaced，插件自己判断的 duplicate，试一试里宿主整体关闭时的 host-disabled：都有说法，不露出原始代码
  assert.equal(skipReasonLabel('replaced'), '被后面替换系统提示词的规则顶掉了');
  assert.equal(skipReasonLabel('duplicate'), '和前面的规则注入了同一段文字');
  assert.equal(skipReasonLabel('host-disabled'), '宿主关闭了提示词注入');
  assert.equal(missReasonLabel('duplicate'), '和前面的规则注入了同一段文字');
  assert.equal(missReasonLabel('model'), '模型不在适用范围里');
  assert.equal(
    missReasonLabel('model', '模型 gpt-4o 不在适用模型里'),
    '模型 gpt-4o 不在适用模型里',
  );
  assert.equal(missReasonLabel('weird'), 'weird');
  setLocale('en-US');
  assert.equal(skipReasonLabel('no-user-message'), 'The request has no user message');
  assert.equal(skipReasonLabel('replaced'), 'Dropped by a later rule that replaces the system prompt');
  assert.equal(skipReasonLabel('host-disabled'), 'The host has prompt injection switched off');
  setLocale('zh-CN');
});

test('model options group by provider and wildcards behave like the plugin', () => {
  const groups = modelGroups([
    { id: 'gpt-4o', name: 'GPT-4o', provider: 'OpenAI' },
    { id: 'claude-sonnet-4.5', name: 'Sonnet', provider: 'Anthropic' },
    { id: 'gpt-4o-mini', name: 'mini', provider: 'OpenAI' },
    { id: 'x', name: 'x', provider: '' },
  ]);
  assert.deepEqual(
    groups.map((group) => [group.provider, group.options.map((option) => option.id)]),
    [
      ['OpenAI', ['gpt-4o', 'gpt-4o-mini']],
      ['Anthropic', ['claude-sonnet-4.5']],
      ['—', ['x']],
    ],
  );
  assert.equal(globMatches('gpt-*', 'GPT-4o'), true);
  assert.equal(globMatches('*', 'anything'), true);
  assert.equal(globMatches('claude-sonnet-4.5*', 'claude-sonnet-4.5@l2'), true);
  assert.equal(globMatches('claude-sonnet-4.5', 'claude-sonnet-4.5@l2'), false);
  assert.equal(globMatches('a.b', 'axb'), false, 'a dot is a dot, not a wildcard');
  assert.equal(globMatches('gpt-(4)', 'gpt-(4)'), true);
  assert.equal(countGlobMatches(['gpt-*'], ['gpt-4o', 'gpt-4o-mini', 'claude-x']), 2);
  assert.equal(countGlobMatches(['gpt-*', 'claude-*'], ['gpt-4o', 'claude-x', 'o1']), 2);
  assert.equal(countGlobMatches([], ['gpt-4o']), 0);
  assert.equal(countGlobMatches(['  '], ['gpt-4o']), 0);
});

test('changing the protocol in the simulator moves a catalog model to that vendor', () => {
  const models = [
    { id: 'gpt-4o', name: 'GPT-4o', provider: 'OpenAI' },
    { id: 'claude-sonnet-4.5', name: 'Sonnet', provider: 'Anthropic' },
    { id: 'gemini-2.5-pro', name: 'Gemini', provider: 'Google' },
  ];
  assert.equal(modelForProtocol(models, 'anthropic', 'gpt-4o'), 'claude-sonnet-4.5');
  assert.equal(modelForProtocol(models, 'gemini', 'claude-sonnet-4.5'), 'gemini-2.5-pro');
  assert.equal(modelForProtocol(models, 'openai', 'gpt-4o'), 'gpt-4o');
  assert.equal(
    modelForProtocol(models, 'openai', 'my-own-model'),
    'my-own-model',
    'a typed model is kept',
  );
  assert.equal(
    modelForProtocol([models[0]], 'anthropic', 'gpt-4o'),
    'gpt-4o',
    'nothing fits, so nothing changes',
  );
  assert.equal(modelForProtocol([], 'anthropic', 'gpt-4o'), 'gpt-4o');
});

test('simulator defaults and segment colours', () => {
  assert.equal(defaultPath('openai', 'gpt-4o'), '/v1/chat/completions');
  assert.equal(defaultPath('anthropic', 'claude-x'), '/v1/messages');
  assert.equal(
    defaultPath('gemini', 'gemini-2.5-pro'),
    '/v1beta/models/gemini-2.5-pro:generateContent',
  );
  assert.equal(defaultPath('gemini', ''), '/v1beta/models/gemini-2.5-pro:generateContent');
  assert.equal(ruleIdOfSource('prompt-inject:default-prompt'), 'default-prompt');
  assert.equal(ruleIdOfSource('plain'), 'plain');
  const ids = ['a', 'b', 'c', 'd', 'e', 'f', 'g'];
  assert.equal(segmentTone(ids, undefined), -1);
  assert.equal(segmentTone(ids, 'a'), 0);
  assert.equal(segmentTone(ids, 'f'), 5);
  assert.equal(segmentTone(ids, 'g'), 0, 'colours rotate after six rules');
  assert.equal(segmentTone(ids, 'unknown'), 0);
});

test('export files round-trip through the import parser', () => {
  setLocale('zh-CN');
  const rules = [
    {
      ...emptyRule(),
      id: 'r1',
      name: '规则一',
      content: { kind: 'text', templateId: '', text: '请用中文' },
    },
    {
      ...emptyRule(),
      id: 'r2',
      name: '规则二',
      content: { kind: 'template', templateId: 'mine', text: '' },
    },
  ];
  const templates = [
    { id: 'mine', name: '我的模板', description: '', tags: ['a'], text: '模板正文' },
  ];
  const file = buildExportFile(rules, templates, new Date('2026-11-10T04:05:06Z'));
  assert.equal(file.format, EXPORT_FORMAT);
  assert.equal(file.version, 2);
  assert.equal(file.exportedAt, '2026-11-10T04:05:06.000Z');
  assert.equal(
    exportFileName(new Date(2026, 10, 10, 6, 5)),
    'prompt-injection-rules-20261110-0605.json',
  );

  const plan = parseImportFile(JSON.stringify(file), DEFAULT_LIMITS, ['reply-zh']);
  assert.deepEqual(plan.errors, []);
  assert.deepEqual(
    plan.rules.map((item) => item.rule.id),
    ['r1', 'r2'],
  );
  assert.deepEqual(
    plan.rules.map((item) => Object.keys(item.problems)),
    [[], []],
    'r2 uses a template the file brings',
  );
  assert.deepEqual(
    plan.templates.map((item) => item.id),
    ['mine'],
  );
  assert.deepEqual(plan.rules[0].rule.content, rules[0].content);
});

test('an import file with far too many rules or templates is refused before anything is built', () => {
  setLocale('zh-CN');
  const rule = { id: 'r', name: '甲', content: { kind: 'text', text: '内容' } };
  const many = Array.from({ length: MAX_IMPORT_RULES + 1 }, () => rule);
  const refused = parseImportFile(JSON.stringify(many));
  assert.equal(refused.rules.length, 0);
  assert.deepEqual(refused.errors, [`文件里的规则太多，最多 ${MAX_IMPORT_RULES} 条`]);

  const template = { id: 't', name: '模板', description: '', tags: [], text: '文本' };
  const templates = Array.from({ length: MAX_IMPORT_TEMPLATES + 1 }, () => template);
  const tooManyTemplates = parseImportFile(
    JSON.stringify({ format: 'starry-prompt-injection', rules: [rule], templates }),
  );
  assert.equal(tooManyTemplates.rules.length, 0);
  assert.deepEqual(tooManyTemplates.errors, [`文件里的模板太多，最多 ${MAX_IMPORT_TEMPLATES} 个`]);

  const atTheLimit = parseImportFile(JSON.stringify(many.slice(0, MAX_IMPORT_RULES)));
  assert.equal(atTheLimit.rules.length, MAX_IMPORT_RULES);
  assert.deepEqual(atTheLimit.errors, []);
});

test('importing reads bare arrays, flags problems and refuses foreign files', () => {
  setLocale('zh-CN');
  assert.deepEqual(parseImportFile('nope').errors, ['文件不是有效的 JSON']);
  assert.deepEqual(parseImportFile('{"format":"something-else","rules":[{}]}').errors, [
    '这不是提示词注入导出的文件',
  ]);
  assert.deepEqual(parseImportFile('{"format":"starry-prompt-injection","rules":[]}').errors, [
    '文件里没有规则',
  ]);
  assert.deepEqual(parseImportFile('42').errors, ['文件里没有规则']);

  const plan = parseImportFile(
    JSON.stringify([
      { id: 'Bad Id!', name: '甲', content: { kind: 'text', text: '内容' } },
      { id: 'ok-id', name: '', content: { kind: 'text', text: '内容' } },
      'not a rule',
      { id: 'gone', name: '乙', content: { kind: 'template', templateId: 'missing' } },
    ]),
    DEFAULT_LIMITS,
    ['reply-zh'],
  );
  assert.equal(plan.rules.length, 3);
  assert.equal(
    plan.rules[0].rule.id,
    '',
    'an id that is not allowed is dropped so the server makes one',
  );
  assert.deepEqual(plan.rules[0].problems, {});
  assert.deepEqual(Object.keys(plan.rules[1].problems), ['name']);
  assert.ok(plan.rules[2].problems['content.templateId']);
  assert.deepEqual(plan.errors, ['第 3 条不是规则，已跳过']);

  const templates = parseImportFile(
    JSON.stringify({
      rules: [{ name: '甲', content: { kind: 'text', text: 'x' } }],
      templates: [
        { id: 'ok', name: 'n', text: 't' },
        { id: 'Not Valid', name: 'n', text: 't' },
        { id: 'no-text', name: 'n' },
      ],
    }),
  );
  assert.deepEqual(
    templates.templates.map((item) => item.id),
    ['ok'],
  );
  assert.deepEqual(templates.errors, ['第 2 个模板不完整，已跳过', '第 3 个模板不完整，已跳过']);
});

test('template drafts are validated like rules', () => {
  setLocale('zh-CN');
  const ok = { name: '模板', description: '', tags: ['a'], text: '正文' };
  assert.deepEqual(templateProblems(ok), {});
  assert.deepEqual(Object.keys(templateProblems({ ...ok, name: ' ', text: '  ' })).sort(), [
    'name',
    'text',
  ]);
  assert.ok(templateProblems({ ...ok, description: 'd'.repeat(201) }).description);
  assert.ok(
    templateProblems({ ...ok, tags: Array.from({ length: 9 }, (_, index) => `t${index}`) }).tags,
  );
  assert.ok(templateProblems({ ...ok, tags: ['t'.repeat(25)] }).tags);
  assert.deepEqual(templateProblems({ ...ok, tags: ['t'.repeat(24)] }), {}, '24 个字符正好是插件接受的上限');
  assert.ok(templateProblems({ ...ok, text: 'a'.repeat(40_001) }).text);
});

test('the plugin state is completed so the page never checks for missing parts', () => {
  const empty = normalizeState(null);
  assert.equal(empty.status, 'standby');
  assert.equal(empty.enabled, true);
  assert.deepEqual(empty.rules, []);
  assert.deepEqual(empty.limits, DEFAULT_LIMITS);
  assert.equal(empty.host.extended, true);
  assert.equal(empty.totals.requests, 0);

  const state = normalizeState({
    status: 'injecting',
    enabled: false,
    timezone: 'Asia/Shanghai',
    host: { registered: true, preview: true, enabled: false, maxBytes: 65536, error: 'x' },
    limits: { maxRules: 10 },
    variables: [{ name: 'model', description: '模型' }, null, {}],
    rules: [
      {
        id: 'r1',
        name: '一',
        content: { kind: 'template', templateId: 'reply-zh' },
        problems: ['坏了', 7],
        stats: { hits: 3, skippedBy: { budget: 2, x: 'bad' } },
      },
    ],
    templates: [{ id: 'reply-zh', name: '中文', tags: ['语言', 5], usedBy: 1, locked: true }],
    totals: { requests: 10, matched: 4 },
    warnings: ['提示', 3],
  });
  assert.equal(state.status, 'injecting');
  assert.equal(state.enabled, false);
  assert.equal(state.host.enabled, false);
  assert.equal(state.host.maxBytes, 65536);
  assert.equal(state.limits.maxRules, 10);
  assert.equal(state.limits.maxRuleTextBytes, 40_000);
  assert.deepEqual(state.variables, [{ name: 'model', description: '模型' }]);
  assert.equal(state.rules[0].index, 0);
  assert.deepEqual(state.rules[0].problems, ['坏了']);
  assert.equal(state.rules[0].stats.hits, 3);
  assert.deepEqual(state.rules[0].stats.skippedBy, { budget: 2, x: 0 });
  assert.equal(state.rules[0].match.streaming, 'any');
  assert.deepEqual(state.templates[0].tags, ['语言']);
  assert.equal(state.templates[0].locked, true);
  assert.equal(state.totals.matched, 4);
  assert.deepEqual(state.warnings, ['提示']);
  assert.equal(normalizeState({ status: 'weird' }).status, 'standby');

  assert.equal(
    enabledRuleCount([summaryOf(), summaryOf({ enabled: false }), summaryOf({ problems: ['坏'] })]),
    1,
  );
  assert.equal(normalizeSummary({ id: 'x', name: 'n' }, 4).index, 4);
});

test('time zone choices and variables', () => {
  setLocale('zh-CN');
  const zones = timezoneChoices('');
  assert.equal(zones[0], 'Asia/Shanghai');
  assert.ok(zones.includes('UTC'));
  assert.equal(
    timezoneChoices('Mars/Base')[0],
    'Mars/Base',
    'a zone that is set but unknown stays selectable',
  );
  assert.equal(isKnownTimezone('Asia/Shanghai'), true);
  assert.equal(isKnownTimezone('Mars/Base'), false);
  assert.equal(isKnownTimezone('  '), false);
  const variables = defaultVariables().map((variable) => variable.name);
  assert.deepEqual(variables, [
    'model',
    'protocol',
    'date',
    'time',
    'datetime',
    'weekday',
    'timezone',
    'apiKeyId',
    'path',
    'stream',
    'userAgent',
    'rule',
  ]);
});
