import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { afterEach, beforeEach, mock, test } from 'node:test';
import { build } from 'esbuild';
import { JSDOM } from 'jsdom';

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', {
  url: 'https://test.example',
  // 否则 document.hidden 一直是 true，页面被当成藏起来的
  pretendToBeVisual: true,
});
for (const name of ['document', 'localStorage', 'Node', 'Element', 'HTMLElement', 'SVGElement']) {
  globalThis[name] = dom.window[name];
}
globalThis.window = dom.window;
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });

// 插件开发页的纯逻辑、日志和审计的读取，在内存里打包；后端接口换成测试给的 logs() 和 audit()。
const compiled = await build({
  stdin: {
    contents: `
      export * from './src/views/settings/components/plugins/pluginMeta';
      export { usePluginLogs, POLL_MS, RETRY_MS, BATCH, KEEP } from './src/views/settings/components/plugins/usePluginLogs';
      export { usePluginAudit, PAGE, FOLLOW_MS, FOLLOW_PLUGIN_MS } from './src/views/settings/components/plugins/usePluginAudit';
      export { prettyJson } from './src/views/settings/components/plugins/prettyJson';
      export { serverText, SERVER_TEMPLATES } from './src/i18n/serverText';
      export { setLocale } from './src/i18n';
      export { createApp, reactive, nextTick } from 'vue';`,
    resolveDir: process.cwd(),
    loader: 'ts',
  },
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  define: { 'process.env.NODE_ENV': '"production"' },
  alias: { '@': path.resolve('src') },
  plugins: [
    {
      name: 'fake-api',
      setup(bundler) {
        bundler.onResolve({ filter: /^@\/api\/plugins$/ }, () => ({ path: 'api', namespace: 'fake' }));
        bundler.onLoad({ filter: /.*/, namespace: 'fake' }, () => ({
          contents: `export const pluginsApi = {
            logs: (...query) => globalThis.pluginLogs(...query),
            audit: (...query) => globalThis.pluginAudit(...query),
          };`,
        }));
      },
    },
  ],
});
const meta = await import(
  `data:text/javascript;base64,${Buffer.from(compiled.outputFiles[0].text).toString('base64')}`
);
meta.setLocale('zh-CN');

const backend = '../service/src/main/java/tech/starryapi/plugin';
const java = Object.fromEntries(
  readdirSync(backend)
    .filter((file) => file.endsWith('.java'))
    .map((file) => [file, readFileSync(`${backend}/${file}`, 'utf8')]),
);
const everything = Object.values(java).join('\n');

function enumOf(file, name) {
  const body = new RegExp(`enum ${name} \\{([^}]*)\\}`).exec(java[file])[1].replace(/\/\/.*$/gm, '');
  return body.split(/[\s,;]+/).filter(Boolean);
}

/** 一条审计，默认是插件的一次成功调用 */
function row(change = {}) {
  return {
    id: 1,
    pluginId: 'demo',
    action: 'HTTP_REQUEST',
    actor: 'plugin:demo',
    outcome: 'SUCCEEDED',
    detail: '',
    at: '2026-12-22T10:00:00Z',
    source: 'PLUGIN',
    actorName: '',
    clientAddress: '',
    operation: 'GET /admin/accounts',
    target: '/admin/accounts',
    status: 200,
    errorCode: '',
    calls: 1,
    durationMs: 10,
    maxDurationMs: 10,
    firstAt: '2026-12-22T10:00:00Z',
    ...change,
  };
}
const legacy = (change = {}) => ({
  id: 1,
  pluginId: 'demo',
  action: 'START',
  actor: 'root-id',
  outcome: 'SUCCEEDED',
  detail: '',
  at: '2026-11-01T10:00:00Z',
  ...change,
});

/* ---------- 与后端对得上 ---------- */

test('every action, result and caller the host can write into the audit has a name on the page', () => {
  const actions = enumOf('PluginAuditEntry.java', 'Action');
  assert.ok(actions.length >= 26, `only ${actions.length} actions were read from the enum`);
  assert.deepEqual(actions.filter((action) => meta.actionLabel(action) === action), []);

  const outcomes = enumOf('PluginAuditEntry.java', 'Outcome');
  assert.deepEqual(outcomes.length, 6);
  assert.deepEqual(outcomes.filter((outcome) => meta.outcomeView(row({ outcome })).label === outcome), []);
  assert.deepEqual(meta.outcomeView(row({ outcome: 'REQUESTED', running: true })), { label: '执行中', tone: 'info' });
  // 每种结果都能筛出来
  assert.deepEqual(meta.OUTCOME_FILTERS.flatMap((option) => option.value.split(',')).sort(), outcomes.sort());

  assert.deepEqual(meta.SOURCES.slice(0, 2), enumOf('PluginAuditEntry.java', 'Source'));
});

test('every event the host writes into the runtime log has a name on the page', () => {
  const events = new Set(
    [...everything.matchAll(/logs\.(?:host|failure)\([^;]*?"([A-Z][A-Z_]{3,})"/g)].map((match) => match[1]),
  );
  assert.ok(events.size >= 20, `only ${events.size} events were found in the sources`);
  // 由操作名拼出来的，和经变量传进去的
  for (const operation of ['INSTALL', 'START', 'STOP', 'RELOAD', 'REMOVE', 'STARTUP', 'DEBUG', 'MODULE_RPC']) {
    events.add(`${operation}_FAILED`);
  }
  for (const event of ['SETTINGS_INVALID', 'WIDGET_INVALID', 'OPERATION_TIMEOUT', 'OPERATION_CANCELLED']) {
    assert.ok(everything.includes(event), `${event} is no longer written`);
    events.add(event);
  }
  const unnamed = [...events].filter(
    (event) => !meta.logLine({ source: 'HOST', event, message: '', level: 'INFO', pluginId: '' }).title,
  );
  assert.deepEqual(unnamed, []);
});

test('every error code of the plugin API is explained', () => {
  const codes = new Set(
    [...everything.matchAll(/"((?:PLUGIN|ROOT|DEVELOPER_MODE|INVALID|CONFLICT)[A-Z_]*)"/g)].map((match) => match[1]),
  );
  // 别的前缀的：直接写在结果后面
  for (const file of ['PluginApiCall.java', 'PluginApiObserver.java']) {
    for (const match of java[file].matchAll(/Outcome\.[A-Z]+, [^;"]*"([A-Z][A-Z_]{4,})"/g)) codes.add(match[1]);
  }
  assert.ok(codes.has('REQUEST_INCOMPLETE'));
  // 运行日志的事件和旧的重启代码，不是接口的错误代码
  for (const other of ['PLUGIN_STATE_WRITE_FAILED', 'PLUGIN']) codes.delete(other);
  assert.ok(codes.size >= 20, `only ${codes.size} codes were found in the sources`);
  assert.deepEqual([...codes].filter((code) => !meta.codeMeaning(code)), []);
  assert.equal(meta.codeMeaning('SOMETHING_NEWER'), '', 'an unknown code is shown as it is, without a made-up meaning');
});

test('every reason to restart has a text in both languages', () => {
  const codes = new Set(
    [...java['PluginRuntime.java'].matchAll(/restart\([^,]+,\s*"[A-Z]+",\s*"([A-Z_]+)"/g)].map((match) => match[1]),
  );
  // 超时和取消的代码经变量传入
  for (const code of ['OPERATION_TIMEOUT', 'OPERATION_CANCELLED']) codes.add(code);
  assert.ok(codes.size >= 11, `only ${codes.size} reasons were found in the sources`);
  const detail = '停止回调失败（IllegalStateException）';
  assert.equal(meta.restartText({ code: 'STOP_FAILED', detail }), detail, 'the host says more than the code');
  meta.setLocale('en-US');
  try {
    assert.deepEqual([...codes].filter((code) => /^[A-Z_]+$|[\u4e00-\u9fff]/.test(meta.restartText({ code, detail }))), []);
  } finally {
    meta.setLocale('zh-CN');
  }
});

test('whatever the host says to a person has an English version', () => {
  const english = JSON.parse(readFileSync('src/i18n/en.json', 'utf8'));
  const parts = meta.SERVER_TEMPLATES.flatMap((template) => template.split(/\{p\d\}/)).filter(Boolean);
  const said = new Set();
  for (const [file, source] of Object.entries(java)) {
    // 脱敏规则里的中文不是说给人看的；要重启的原因由页面按代码翻译
    if (file === 'PluginLogText.java') continue;
    const code = source.replace(/\/\*[^]*?\*\/|^\s*\/\/.*$/gm, '').replace(/\brestart\([^;]*;/g, '');
    for (const [, text] of code.matchAll(/"((?:[^"\\]|\\.)*[\u4e00-\u9fff](?:[^"\\]|\\.)*)"/g)) said.add(text);
  }
  assert.ok(said.size >= 60, `only ${said.size} texts were found in the sources`);
  assert.deepEqual([...said].filter((text) => !Object.hasOwn(english, text) && !parts.includes(text)), []);
});

test('what the host says with a value in it is translated too', () => {
  const english = JSON.parse(readFileSync('src/i18n/en.json', 'utf8'));
  for (const template of meta.SERVER_TEMPLATES) {
    assert.ok(Object.hasOwn(english, template), `no English text: ${template}`);
    for (const fixed of template.split(/\{p\d\}/).filter(Boolean)) {
      assert.ok(everything.includes(fixed), `the host no longer says: ${fixed}`);
    }
  }
  const failed = '插件操作失败（IllegalStateException），请检查插件兼容性与运行日志';
  assert.equal(meta.serverText(failed), failed);
  meta.setLocale('en-US');
  try {
    assert.equal(meta.serverText(failed), 'The plugin failed (IllegalStateException). Check its compatibility and the runtime log.');
    assert.equal(meta.serverText('间隔：需要模型 ID 列表，最多 200 个'), '间隔: must be a list of at most 200 model IDs');
    assert.equal(meta.serverText('请先启动插件'), 'Start the plugin first', 'a whole sentence is a key of its own');
    assert.equal(meta.serverText('没有登记过的话'), '没有登记过的话');
    // 日志里的同样翻译；插件自己写的不动
    const line = (change) => meta.logLine({ source: 'HOST', event: 'START_FAILED', message: '', ...change }).message;
    assert.equal(line({ message: '请先启动插件' }), 'Start the plugin first');
    assert.equal(line({ source: 'PLUGIN', message: '请先启动插件' }), '请先启动插件');
    assert.doesNotMatch(
      line({ event: 'RESTART_REQUIRED', message: '托管任务在清理等待期内未退出', fields: { code: 'TASKS_STILL_RUNNING' } }),
      /[\u4e00-\u9fff]/,
    );
  } finally {
    meta.setLocale('zh-CN');
  }
});

test('a code the page does not know is shown as it is', () => {
  assert.equal(meta.actionLabel('TELEPORT'), 'TELEPORT');
  assert.equal(meta.actionLabel('constructor'), 'constructor');
  assert.equal(meta.outcomeView(row({ outcome: 'EXPLODED' })).label, 'EXPLODED');
  assert.deepEqual(meta.stateView('HIBERNATING'), { label: 'HIBERNATING', tone: 'muted' });
  assert.deepEqual(meta.providedBy(['TELEPATHY', 'UPSTREAM']), [meta.providedBy(['UPSTREAM'])[0], 'TELEPATHY']);
  assert.deepEqual(meta.providedBy(undefined), [], 'the running backend is older than the page');
});

/* ---------- 审计：一行是一次调用 ---------- */

test('identical calls that follow each other are one line with their number', () => {
  const lines = meta.auditLines([
    row({ id: 3, at: '2026-12-22T10:20:00Z', firstAt: '2026-12-22T10:10:00Z', calls: 5, durationMs: 50, maxDurationMs: 30 }),
    row({ id: 2, at: '2026-12-22T10:09:00Z', firstAt: '2026-12-22T10:01:00Z', calls: 4, durationMs: 40, maxDurationMs: 35 }),
    row({ id: 1, at: '2026-12-22T10:00:00Z' }),
  ]);
  assert.equal(lines.length, 1);
  const [line] = lines;
  assert.equal(line.calls, 10);
  assert.equal(line.durationMs, 100);
  assert.equal(line.maxDurationMs, 35);
  assert.equal(line.firstAt, '2026-12-22T10:00:00Z');
  assert.equal(line.lastAt, '2026-12-22T10:20:00Z');
  assert.deepEqual(line.rows.map((item) => item.id), [3, 2, 1]);
});

test('what differs in anything but its time stays apart', () => {
  const base = row({ id: 1 });
  for (const change of [
    { pluginId: 'other' },
    { actor: 'plugin:other' },
    { action: 'HTTP_STREAM' },
    { operation: 'PUT /admin/accounts' },
    { target: '/admin/accounts/2' },
    { clientAddress: '10.0.0.1' },
    { outcome: 'DENIED' },
    { status: 201 },
    { errorCode: 'CONFLICT' },
    { detail: 'route=direct' },
    { source: 'MANAGEMENT' },
    { at: '2026-12-20T10:00:00Z' },
  ]) {
    assert.equal(meta.auditLines([base, row({ id: 2, ...change })]).length, 2, JSON.stringify(change));
  }
  // 中间隔着别的调用，也不合并：时间顺序要看得出来
  assert.equal(
    meta.auditLines([
      row({ id: 3, at: '2026-12-22T10:02:00Z' }),
      row({ id: 2, at: '2026-12-22T10:01:00Z', action: 'EGRESS' }),
      row({ id: 1, at: '2026-12-22T10:00:00Z' }),
    ]).length,
    3,
  );
  // 没有结果的和升级前的，每条单独一行
  assert.equal(meta.auditLines([row({ id: 2, outcome: 'REQUESTED' }), row({ id: 1, outcome: 'REQUESTED' })]).length, 2);
  assert.equal(meta.auditLines([legacy({ id: 2 }), legacy({ id: 1 })]).length, 2);
});

test('lines are in the order of their time: counted calls are written late and have higher ids', () => {
  const lines = meta.auditLines([
    row({ id: 9, at: '2026-12-22T10:00:00Z' }),
    row({ id: 8, at: '2026-12-22T10:05:00Z', source: 'MANAGEMENT', action: 'STOP', actor: 'root-id' }),
    row({ id: 7, at: '2026-12-22T10:05:00Z', source: 'MANAGEMENT', action: 'START', actor: 'root-id' }),
  ]);
  assert.deepEqual(lines.map((line) => line.row.id), [8, 7, 9]);
});

test('days are local days, newest first, and named when they are near', () => {
  const now = new Date(2026, 11, 22, 12, 0, 0);
  const at = (day, hour) => new Date(2026, 11, day, hour).toISOString();
  const lines = meta.auditLines([
    row({ id: 4, at: at(22, 1), action: 'EGRESS' }),
    row({ id: 3, at: at(21, 23) }),
    row({ id: 2, at: at(21, 1), action: 'EGRESS' }),
    row({ id: 1, at: at(1, 1) }),
  ]);
  const days = meta.auditDays(lines, now);
  assert.deepEqual(days.map((day) => day.lines.length), [1, 2, 1]);
  assert.deepEqual(days.slice(0, 2).map((day) => day.label), ['今天', '昨天']);
  assert.match(days[2].label, /12月1日/);
  assert.match(meta.dayLabel(new Date(2025, 0, 2, 12).toISOString(), now), /2025/);
  assert.equal(meta.dayLabel('nonsense', now), '—');
});

test('a call without a result is running or has none, as the host says', () => {
  for (const source of ['MANAGEMENT', 'PLUGIN']) {
    assert.equal(meta.outcomeView(row({ outcome: 'REQUESTED', source, running: true })).label, '执行中');
    assert.equal(meta.outcomeView(row({ outcome: 'REQUESTED', source, running: false })).label, '没有结果');
  }
  // 升级前每个操作的前后各有一行，前一行不是「没有结果」
  assert.equal(meta.outcomeView(legacy({ outcome: 'REQUESTED' })).label, '已发起');
});

test('every operation of an administrator has a line of its own, panel commands aside', () => {
  const started = (id, change) => row({ id, source: 'MANAGEMENT', action: 'START', actor: 'root-id', callId: `call-${id}`, ...change });
  assert.equal(meta.auditLines([started(2), started(1)]).length, 2, 'two starts are two operations');
  assert.equal(meta.auditLines([started(2, { action: 'MODULE_RPC' }), started(1, { action: 'MODULE_RPC' })]).length, 1);
  assert.equal(meta.auditLines([started(2, { callId: null, outcome: 'DENIED' }), started(1, { callId: null, outcome: 'DENIED' })]).length, 1, 'counted by the host');
});

test('a line stays the same line when its result comes or more is counted into it', () => {
  const keys = (...rows) => meta.auditLines(rows).map((line) => line.key);
  const at = (minute) => `2026-12-22T10:0${minute}:00Z`;
  const stop = (change) => row({ source: 'MANAGEMENT', action: 'STOP', actor: 'root-id', callId: 'call-a', ...change });
  assert.deepEqual(keys(stop({ id: 8, outcome: 'REQUESTED', running: true })), keys(stop({ id: 9 })));
  const older = row({ id: 3, at: at(1) });
  assert.deepEqual(keys(row({ id: 7, at: at(5) }), row({ id: 5, at: at(3) }), older), keys(row({ id: 5, at: at(3) }), older));
  // 开启开发者模式先记成功，之后又失败：两行，各有各的键
  const twice = keys(stop({ id: 9, outcome: 'FAILED', at: at(2) }), stop({ id: 8, at: at(1) }));
  assert.equal(new Set(twice).size, 2);
});

test('the newest page that is read again replaces its part of the list', () => {
  const requested = (id) => row({ id, outcome: 'REQUESTED', callId: 'call-a', running: true });
  const ids = ({ rows }) => rows.map((item) => item.id);
  // 有结果了：后端不再给执行前的那条，它在这一页的范围里
  let renewed = meta.renewRows([requested(9), row({ id: 8 }), row({ id: 3 })], [row({ id: 10, callId: 'call-a' }), row({ id: 8 })], true);
  assert.deepEqual([ids(renewed), renewed.joined], [[10, 8, 3], true]);
  // 执行前的那条在更早的一页里
  renewed = meta.renewRows([row({ id: 8 }), requested(3), row({ id: 2 })], [row({ id: 10, callId: 'call-a' }), row({ id: 8 })], true);
  assert.deepEqual(ids(renewed), [10, 8, 2]);
  // 没有编号的（合并计数的）不会互相抵消
  renewed = meta.renewRows([row({ id: 8 }), row({ id: 2, outcome: 'REQUESTED' })], [row({ id: 9 }), row({ id: 8 })], true);
  assert.deepEqual(ids(renewed), [9, 8, 2]);
  // 中间隔着没读到的：不接在一起
  renewed = meta.renewRows([row({ id: 8 }), row({ id: 7 })], [row({ id: 30 }), row({ id: 29 })], true);
  assert.deepEqual([ids(renewed), renewed.joined], [[30, 29], false]);
  // 一页没满：就是全部
  assert.deepEqual(ids(meta.renewRows([row({ id: 8 }), row({ id: 1 })], [row({ id: 8 })], false)), [8]);
  assert.deepEqual(ids(meta.renewRows([], [], false)), []);
});

test('the conditions a row can be compared with are applied on the page at once', () => {
  const none = { plugin: '', source: '', outcome: '', q: '' };
  const matches = (item, change) => meta.matchesAudit(item, { ...none, ...change });
  assert.ok(matches(row(), {}) && matches(row(), { plugin: 'demo', source: 'PLUGIN', outcome: 'SUCCEEDED' }));
  assert.ok(!matches(row(), { plugin: 'other' }) && !matches(row(), { source: 'MANAGEMENT' }));
  assert.ok(matches(row({ outcome: 'TIMEOUT' }), { outcome: 'FAILED,TIMEOUT' }) && !matches(row(), { outcome: 'FAILED,TIMEOUT' }));
  assert.ok(matches(row(), { q: 'only the host can look for a text' }));
  assert.ok(matches(legacy(), { source: 'LEGACY' }) && !matches(legacy(), { source: 'PLUGIN' }));
});

test('rows from before the audit moved to the API read as they were meant', () => {
  assert.equal(meta.sourceOf(legacy()), 'LEGACY');
  assert.equal(meta.outcomeView(legacy({ action: 'DEVELOPER_MODE', outcome: 'ENABLED' })).label, '已开启');
  assert.equal(meta.objectOf(legacy({ pluginId: '*' })).text, '', 'the old "*" was a call about no plugin');
  // 重启诊断：原因代码在结果里
  const diagnosis = legacy({ action: 'RESTART_REQUIRED', outcome: 'TASKS_STILL_RUNNING', detail: 'a task did not end' });
  assert.deepEqual(meta.outcomeView(diagnosis), { label: '需重启', tone: 'danger' });
  assert.equal(meta.answerCode(diagnosis), 'TASKS_STILL_RUNNING');
  assert.deepEqual(meta.detailOf(diagnosis), { pairs: [], text: 'a task did not end' });
  assert.deepEqual(meta.detailOf(legacy({ detail: 'a=b' })), { pairs: [], text: 'a=b' }, 'an old sentence is not taken apart');
});

test('the answer is the status, or the code when there was none', () => {
  assert.equal(meta.answerCode(row({ status: 503, errorCode: 'X' })), '503');
  assert.equal(meta.answerCode(row({ status: null, errorCode: 'NOT_SENT' })), 'NOT_SENT');
  assert.equal(meta.answerCode(row({ status: null, errorCode: '' })), '');
});

test('details are pairs, with quotes and escapes undone, and anything else is left as a sentence', () => {
  const pairs = (detail) => meta.detailOf(row({ detail })).pairs.map((pair) => [pair.name, pair.value]);
  assert.deepEqual(pairs('route=direct model_prefix=demo-'), [
    ['route', '服务器直连'],
    ['model_prefix', 'demo-'],
  ]);
  assert.deepEqual(pairs('file="my plugin \\"v2\\".jar" version=1.0.0'), [
    ['file', 'my plugin "v2".jar'],
    ['version', '1.0.0'],
  ]);
  assert.deepEqual(pairs('answer="ok=false"'), [['answer', '没有执行成功（ok=false）']]);
  assert.deepEqual(pairs('command=""'), [['command', '']]);
  assert.deepEqual(meta.detailOf(row({ detail: 'not a list = of pairs' })), { pairs: [], text: 'not a list = of pairs' });
  assert.deepEqual(meta.detailOf(row({ detail: '' })), { pairs: [], text: '' });
  // 名字和值恰好是对象自带的成员名
  assert.deepEqual(pairs('constructor=toString'), [['constructor', 'toString']]);
});

test('details as the host writes them are read back', () => {
  // PluginLogText.field 的写法：空、含空格、引号、等号、反斜杠或控制字符的值加引号
  const source = java['PluginLogText.java'];
  assert.match(source, /static .*(quoted|pair|field)/i);
  const highlight = meta.detailHighlight(
    row({ source: 'MANAGEMENT', action: 'INSTALL', detail: 'file="a b.jar" version=2.0.0 replaces=1.0.0 sha256=abc' }),
  );
  assert.equal(highlight, 'a b.jar · 2.0.0');
});

test('what a call was about is said once', () => {
  assert.deepEqual(meta.objectOf(row()), { text: '', full: '' }, 'the path is the route already shown');
  assert.equal(meta.objectOf(row({ operation: 'GET /admin/accounts/{accountId}', target: '/admin/accounts/7' })).text, '/admin/accounts/7');
  assert.equal(meta.objectOf(row({ action: 'EGRESS', operation: 'PluginEgress.exchange', target: 'POST https://api.example' })).text, 'POST https://api.example');
  assert.deepEqual(
    meta.objectOf(row({ action: 'SERVICE', operation: 'PluginContext.service', target: 'tech.starryapi.proxy.PluginEgress' })),
    { text: 'PluginEgress', full: 'tech.starryapi.proxy.PluginEgress' },
  );
  assert.equal(meta.objectOf(row({ target: '*' })).text, '多个对象');
  assert.equal(meta.objectOf(row({ source: 'MANAGEMENT', action: 'START', pluginId: '*' })).text, '多个插件');
  assert.equal(meta.objectOf(row({ source: 'MANAGEMENT', action: 'START', pluginId: 'demo' })).text, 'demo');
});

test('the caller is the plugin or an administrator by name', () => {
  assert.deepEqual(meta.callerOf(row()), { name: 'demo', plugin: true, full: 'plugin:demo' });
  assert.deepEqual(meta.callerOf(row({ actor: 'id-1', actorName: 'admin' })), { name: 'admin', plugin: false, full: 'id-1' });
  assert.equal(meta.callerOf(legacy(), new Map([['root-id', 'admin']])).name, 'admin');
  assert.equal(meta.callerOf(legacy()).name, 'root-id', 'nobody knows the name: the id');
  assert.equal(meta.callerOf(legacy({ actor: '' })).name, '系统');
});

test('calls that were counted together say so instead of a sign nobody knows', () => {
  assert.equal(/static final String MANY = "(.*)";/.exec(java['PluginAudit.java'])[1], meta.MANY);
  const names = new Map([['*', '不会用到']]);
  // 同一个管理员的：插件和地址各有多个
  const his = row({ source: 'MANAGEMENT', action: 'MODULE_RPC', pluginId: '*', actor: 'id-1', actorName: 'helper', clientAddress: '*' });
  assert.deepEqual([meta.objectOf(his).text, meta.callerOf(his, names).name, meta.addressOf(his)], ['多个插件', 'helper', '多个地址']);
  // 暂存满了以后，连调用方也不再区分
  const everybody = row({ pluginId: '*', actor: '*', actorName: '*', target: '*', operation: '' });
  assert.deepEqual(meta.callerOf(everybody, names), { name: '多个调用方', plugin: false, full: '' });
  assert.equal(meta.objectOf(everybody).text, '多个对象');
  assert.equal(meta.addressOf(row({ clientAddress: '10.0.0.1' })), '10.0.0.1');
  assert.equal(meta.addressOf(legacy()), '', 'an old row has no address');
});

test('a plugin that went on when developer mode was turned off is named on the line itself', () => {
  const off = row({ source: 'MANAGEMENT', action: 'DEVELOPER_MODE_OFF', pluginId: '', detail: 'developer_mode=off not_stopped=one,two' });
  assert.equal(meta.detailHighlight(off), '没停掉：one,two');
  assert.deepEqual(meta.detailOf(off).pairs.map((pair) => pair.label), ['开发者模式', '没有停掉的插件']);
  assert.equal(meta.detailHighlight({ ...off, detail: 'developer_mode=off' }), '');
});

/* ---------- 运行日志 ---------- */

test('every line of the log has the same parts, wherever it comes from', () => {
  assert.deepEqual(
    meta.logLine({
      source: 'HOST',
      event: 'STARTED',
      message: '',
      fields: { duration_ms: '8', version: '1.0.0' },
    }),
    { code: 'STARTED', title: '已启动', message: '', fields: [['duration_ms', '8'], ['version', '1.0.0']] },
  );
  // 插件自己起的事件名，原样显示；和宿主同名也不冒充宿主
  assert.deepEqual(meta.logLine({ source: 'PLUGIN', event: 'STARTED', message: 'up', fields: {} }), {
    code: 'STARTED',
    title: '',
    message: 'up',
    fields: [],
  });
  assert.deepEqual(meta.logLine({ source: 'PLUGIN', event: 'MESSAGE', message: 'hi' }), {
    code: '',
    title: '',
    message: 'hi',
    fields: [],
  });
  // 后端还没重启：只有 message
  assert.deepEqual(meta.logLine({ message: 'old' }), { code: '', title: '', message: 'old', fields: [] });
});

test('a call in the log reads like the same call in the audit', () => {
  const call = (fields, event = 'HTTP_REQUEST') => meta.logLine({ source: 'API', event, message: '', fields });
  assert.deepEqual(
    call({ operation: 'GET /admin/accounts', target: '/admin/accounts', outcome: 'SUCCEEDED', status: '200', duration_ms: '4' }),
    { code: 'GET /admin/accounts', title: '调用服务接口', message: '200 · 4 ms', fields: [] },
  );
  assert.equal(
    call({ operation: 'PluginEgress.exchange', target: 'POST https://api.example', outcome: 'FAILED', code: 'NOT_SENT', duration_ms: '1500', route: 'direct' }, 'EGRESS').message,
    'POST https://api.example · 失败 · NOT_SENT · 1.5 s',
  );
  assert.deepEqual(
    call({ operation: 'PluginEgress.exchange', target: 'x', outcome: 'SUCCEEDED', route: 'direct' }, 'EGRESS').fields,
    [['route', 'direct']],
  );
});

test('the page filters the log as the host does', () => {
  const entry = {
    pluginId: 'demo',
    level: 'WARN',
    source: 'HOST',
    event: 'STOP_FAILED',
    message: 'Text',
    fields: { task: 'Sweep' },
    error: { type: 'java.lang.IllegalStateException', causes: ['java.io.IOException'], frames: ['at demo.Main.stop(Main.java:9)'] },
  };
  const none = { plugin: '', level: '', source: '', q: '' };
  const matches = (change) => meta.matchesLog(entry, { ...none, ...change });
  assert.ok(matches({}));
  assert.deepEqual(['DEBUG', 'INFO', 'WARN', 'ERROR'].map((level) => matches({ level })), [true, true, true, false]);
  assert.ok(matches({ plugin: 'demo' }) && !matches({ plugin: 'dem' }));
  assert.ok(matches({ source: 'HOST' }) && !matches({ source: 'PLUGIN' }));
  for (const q of ['text', 'stop_failed', 'task=sweep', 'illegalstate', 'ioexception', 'main.java:9', ' DEMO ']) {
    assert.ok(matches({ q }), q);
  }
  assert.ok(!matches({ q: 'absent' }));
  assert.ok(meta.matchesLog({ pluginId: 'demo', level: 'INFO', message: 'old' }, { ...none, source: 'PLUGIN' }));
});

test('a search finds what the page shows: names stand for codes', () => {
  assert.deepEqual(meta.actionCodes('停止'), ['STOP']);
  assert.deepEqual(meta.actionCodes(' 开发者模式 ').sort(), ['DEVELOPER_MODE', 'DEVELOPER_MODE_OFF', 'DEVELOPER_MODE_ON']);
  assert.deepEqual(meta.actionCodes(''), []);
  assert.deepEqual(meta.actionCodes('/admin/accounts'), []);
  assert.ok(meta.eventCodes('启动失败').includes('START_FAILED'));
  assert.deepEqual(meta.eventCodes('访问外部服务'), ['EGRESS'], 'a call in the log has the name of the action in the audit');
  assert.deepEqual(meta.outcomeCodes('超时'), ['TIMEOUT']);
  assert.deepEqual(meta.outcomeCodes('成功'), [], 'the page does not write it at a call that succeeded');
  assert.deepEqual(meta.outcomeCodes(''), []);
  const none = { plugin: '', level: '', source: '', q: '' };
  const failed = { pluginId: 'demo', level: 'ERROR', source: 'HOST', event: 'START_FAILED', message: '', fields: {} };
  assert.ok(meta.matchesLog(failed, { ...none, q: '启动失败' }));
  assert.ok(!meta.matchesLog(failed, { ...none, q: '停止失败' }));
  // 插件自己起了同名的事件，页面不给它名称，也就搜不到
  assert.ok(!meta.matchesLog({ ...failed, source: 'PLUGIN' }, { ...none, q: '启动失败' }));
  meta.setLocale('en-US');
  try {
    assert.deepEqual(meta.actionCodes('stop plugin'), ['STOP']);
  } finally {
    meta.setLocale('zh-CN');
  }
});

test('a configuration is laid out without changing anything in it', () => {
  const bare = (json) => json.replace(/("[^"\\]*(?:\\.[^"\\]*)*")|\s+/g, '$1');
  const source =
    '{"channelId":1234567890123456789,"rate":1.0,"big":1e400,"a":1,"a":2,"text":"{ \\"x\\": [1, 2] }\\u4e2d","none":{},"list":[ ],"deep":[{"b":[true,null]}],"last":-0}';
  const text = meta.prettyJson(source);
  assert.equal(bare(text), bare(source));
  assert.equal(meta.prettyJson(text), text, 'laying it out again changes nothing');
  assert.equal(
    meta.prettyJson('{"a":[1,{"b":"c:d,e"}],"n":{},"l":[]}'),
    '{\n  "a": [\n    1,\n    {\n      "b": "c:d,e"\n    }\n  ],\n  "n": {},\n  "l": []\n}',
  );
  assert.equal(meta.prettyJson('"only a text"'), '"only a text"');
  for (const broken of ['', '{"a":1', '{a:1}', 'not json']) assert.equal(meta.prettyJson(broken), broken);
});

test('the code is valid on the page for as long as on the host', () => {
  const seconds = Number(/expires = Instant\.now\(\)\.plusSeconds\((\d+)\)/.exec(java['PluginSecurityService.java'])[1]);
  const dialog = readFileSync('src/views/settings/components/plugins/DeveloperModeDialog.vue', 'utf8');
  assert.equal(Number(/CODE_VALID_MS = (\d+) \* 60_000/.exec(dialog)[1]) * 60, seconds);
});

test('durations, sizes and times', () => {
  assert.deepEqual(
    [0, 0.4, 1, 999.4, 999.6, 9_949, 9_950, 59_400, 59_600, 60_000, 61_000, 3_600_000].map(meta.formatDuration),
    ['< 1 ms', '< 1 ms', '1 ms', '999 ms', '1.0 s', '9.9 s', '10 s', '59 s', '1 min', '1 min', '1 min 1 s', '60 min'],
  );
  assert.deepEqual([null, undefined, Number.NaN].map(meta.formatDuration), ['—', '—', '—']);
  assert.deepEqual(
    [0, 1023, 1024, 1024 * 1023, 1024 * 1024 - 1, 1024 * 1024, 32 * 1024 * 1024].map(meta.formatSize),
    ['0 B', '1023 B', '1 KiB', '1023 KiB', '1.0 MiB', '1.0 MiB', '32.0 MiB'],
  );
  const at = new Date(2026, 11, 22, 9, 5, 3, 7).toISOString();
  assert.equal(meta.clock(at), '09:05:03');
  assert.equal(meta.clock(at, true), '09:05:03.007');
  assert.equal(meta.clock('nonsense'), '—');
});

/* ---------- 日志的读取 ---------- */

let app;
let queries;
let answers;

/** 挂一个只有日志读取的组件；answers 里依次是每次读取的回答（数组、错误或 Promise） */
async function mounted(filter = { plugin: '', level: '', source: '', q: '' }) {
  const { state, read } = await reading(filter, meta.usePluginLogs);
  return { state, logs: read };
}
async function reading(filter, use) {
  const state = meta.reactive(filter);
  let read;
  app = meta.createApp({
    setup() {
      read = use(() => ({ ...state }));
      return () => null;
    },
  });
  app.mount(document.createElement('div'));
  await settle();
  return { state, read };
}
const settle = async () => {
  for (let turn = 0; turn < 6; turn += 1) await Promise.resolve();
  await meta.nextTick();
};
const entry = (sequence, change = {}) => ({
  sequence,
  at: '2026-12-22T10:00:00Z',
  pluginId: 'demo',
  level: 'INFO',
  message: `line ${sequence}`,
  source: 'PLUGIN',
  ...change,
});
const sequences = (logs) => logs.shown.value.map((item) => item.sequence);

beforeEach(() => {
  mock.timers.enable({ apis: ['setTimeout'] });
  queries = [];
  answers = [];
  globalThis.pluginLogs = globalThis.pluginAudit = async (query) => {
    queries.push(query);
    const answer = answers.shift() ?? [];
    if (answer instanceof Error) throw answer;
    return answer;
  };
});
afterEach(() => {
  app?.unmount();
  app = undefined;
  mock.timers.reset();
});

test('the log is read once in full and then only for what is new', async () => {
  answers = [[entry(1), entry(2)], [entry(3)], []];
  const { logs } = await mounted();
  assert.deepEqual(sequences(logs), [1, 2]);
  assert.equal(logs.state.value, 'ready');
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.deepEqual(sequences(logs), [1, 2, 3]);
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.deepEqual(queries.map((query) => query.after), [0, 2, 3]);
});

const batch = (from, length) => Array.from({ length }, (_, index) => entry(from + index));

test('no more lines are kept than the page can carry', async () => {
  const some = meta.BATCH - 1;
  answers = Array.from({ length: 5 }, (_, turn) => batch(1 + turn * some, some));
  const { logs } = await mounted();
  for (let turn = 0; turn < 4; turn += 1) {
    mock.timers.tick(meta.POLL_MS);
    await settle();
  }
  assert.equal(logs.entries.value.length, meta.KEEP);
  assert.deepEqual([sequences(logs)[0], sequences(logs).at(-1)], [5 * some - meta.KEEP + 1, 5 * some]);
});

test('when more was written than one read gives, the rest is read at once', async () => {
  answers = [batch(1, 20), batch(21, meta.BATCH), batch(21 + meta.BATCH, meta.BATCH), batch(21 + 2 * meta.BATCH, 3)];
  const { logs } = await mounted();
  mock.timers.tick(meta.POLL_MS);
  await settle();
  await settle();
  assert.deepEqual(queries.map((query) => query.after), [0, 20, 20 + meta.BATCH, 20 + 2 * meta.BATCH]);
  assert.deepEqual(sequences(logs), batch(1, 23 + 2 * meta.BATCH).map((item) => item.sequence), 'nothing is missing in between');
  assert.deepEqual([...new Set(queries.map((query) => query.limit))], [meta.BATCH]);
});

test('a plugin that writes faster than the page reads does not keep it reading', async () => {
  answers = [[entry(1)], ...Array.from({ length: 20 }, (_, turn) => batch(2 + turn * meta.BATCH, meta.BATCH))];
  await mounted();
  mock.timers.tick(meta.POLL_MS);
  for (let turn = 0; turn < 10; turn += 1) await settle();
  assert.equal(queries.length, 1 + meta.KEEP / meta.BATCH);
  mock.timers.tick(meta.POLL_MS);
  for (let turn = 0; turn < 10; turn += 1) await settle();
  assert.equal(queries.length, 1 + (2 * meta.KEEP) / meta.BATCH, 'and goes on from there the next time');
});

test('older lines are read on request and put in front', async () => {
  answers = [batch(1001, meta.BATCH), batch(501, meta.BATCH), new Error('gone'), batch(480, 21)];
  const { logs } = await mounted();
  assert.equal(logs.older.value, true, 'a full read says that there can be more');
  await logs.loadOlder();
  assert.deepEqual([sequences(logs)[0], sequences(logs).length, logs.older.value], [501, 2 * meta.BATCH, true]);
  await logs.loadOlder();
  assert.deepEqual([logs.olderError.value, logs.error.value, sequences(logs).length], ['gone', '', 2 * meta.BATCH]);
  await logs.loadOlder();
  assert.deepEqual([sequences(logs)[0], logs.older.value, logs.olderError.value], [480, false, '']);
  assert.deepEqual(queries.map((query) => query.before), [undefined, 1001, 501, 501]);
});

test('a server that does not know "before" yet makes no line appear twice', async () => {
  answers = [batch(1001, meta.BATCH), batch(1001, meta.BATCH)];
  const { logs } = await mounted();
  await logs.loadOlder();
  assert.deepEqual([sequences(logs)[0], sequences(logs).length, logs.older.value], [1001, meta.BATCH, false]);
});

test('an answer with older lines is dropped when the list has started again meanwhile', async () => {
  let late;
  answers = [batch(1001, meta.BATCH), new Promise((resolve) => (late = resolve)), [entry(7)]];
  const { state, logs } = await mounted();
  const older = logs.loadOlder();
  state.plugin = 'demo';
  await settle();
  assert.deepEqual([sequences(logs), logs.loadingOlder.value], [[7], false]);
  late(batch(501, meta.BATCH));
  await older;
  assert.deepEqual([sequences(logs), logs.older.value], [[7], false]);
});

test('new lines that come while older ones are read stay', async () => {
  let late;
  answers = [batch(1001, meta.BATCH), new Promise((resolve) => (late = resolve)), [entry(1501)]];
  const { logs } = await mounted();
  const older = logs.loadOlder();
  mock.timers.tick(meta.POLL_MS);
  await settle();
  late(batch(990, 11));
  await older;
  assert.deepEqual([sequences(logs)[0], sequences(logs).at(-1), sequences(logs).length], [990, 1501, meta.BATCH + 12]);
});

test('while the log is read for another filter there is not "nothing" yet', async () => {
  let answer;
  answers = [[entry(1)], new Promise((resolve) => (answer = resolve))];
  const { state, logs } = await mounted();
  assert.equal(logs.pending.value, false);
  state.source = 'HOST';
  await settle();
  assert.deepEqual([sequences(logs), logs.pending.value], [[], true]);
  answer([]);
  await settle();
  assert.equal(logs.pending.value, false);
});

test('a filter that could not be read is read in full the next time', async () => {
  answers = [[entry(5, { level: 'ERROR' })], new Error('gone'), [entry(4), entry(5, { level: 'ERROR' })]];
  const { state, logs } = await mounted({ plugin: '', level: 'ERROR', source: '', q: '' });
  state.level = '';
  await settle();
  assert.equal(logs.error.value, 'gone');
  mock.timers.tick(meta.RETRY_MS);
  await settle();
  assert.deepEqual(sequences(logs), [4, 5], 'also what is older than the lines that were there');
  assert.deepEqual(queries.map((query) => query.after), [0, 0, 0]);
});

test('only a reload somebody asked for shows as one', async () => {
  let answer;
  answers = [[entry(1)], new Promise((resolve) => (answer = resolve)), new Promise((resolve) => (answer = resolve))];
  const { logs } = await mounted();
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.equal(queries.length, 2, 'the timer reads');
  assert.equal(logs.reloading.value, false);
  answer([]);
  await settle();
  const reload = logs.reload();
  assert.equal(logs.reloading.value, true);
  answer([entry(1)]);
  await reload;
  assert.equal(logs.reloading.value, false);
});

test('the search sends the events whose names it matches', async () => {
  const { state } = await mounted();
  state.q = ' 启动失败 ';
  await settle();
  assert.deepEqual([queries.at(-1).q, queries.at(-1).event.split(',').includes('START_FAILED')], ['启动失败', true]);
  state.q = '被拒绝';
  await settle();
  assert.equal(queries.at(-1).outcome, 'DENIED');
  state.q = 'boom';
  await settle();
  assert.deepEqual([queries.at(-1).event, queries.at(-1).outcome], ['', '']);
});

test('a read that fails keeps what is shown, says so, and is tried again later', async () => {
  answers = [[entry(1)], new Error('gone'), [entry(2)]];
  const { logs } = await mounted();
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.equal(logs.error.value, 'gone');
  assert.equal(logs.state.value, 'ready');
  assert.deepEqual(sequences(logs), [1]);
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.equal(queries.length, 2, 'not yet');
  mock.timers.tick(meta.RETRY_MS - meta.POLL_MS);
  await settle();
  assert.equal(logs.error.value, '');
  assert.deepEqual(sequences(logs), [1, 2]);
});

test('a first read that fails is an error of the page, and recovers by itself', async () => {
  answers = [new Error('gone'), [entry(1)]];
  const { logs } = await mounted();
  assert.equal(logs.state.value, 'error');
  mock.timers.tick(meta.RETRY_MS);
  await settle();
  assert.equal(logs.state.value, 'ready');
  assert.deepEqual(sequences(logs), [1]);
});

test('a late answer to an older filter is dropped', async () => {
  let late;
  answers = [[entry(1)], new Promise((resolve) => (late = resolve)), [entry(5, { pluginId: 'other' })]];
  const { state, logs } = await mounted();
  state.plugin = 'slow';
  await settle();
  state.plugin = 'other';
  await settle();
  late([entry(9, { pluginId: 'slow' })]);
  await settle();
  assert.deepEqual(logs.entries.value.map((item) => item.sequence), [5]);
  assert.deepEqual(queries.map((query) => query.plugin), ['', 'slow', 'other']);
});

test('clearing hides what was there until the log is read again', async () => {
  // 后端最新的一条是 4：级别更低，页面上没有显示
  answers = [[entry(1), entry(2)], [entry(4, { level: 'DEBUG' })], [entry(5)], [entry(5)], [entry(1), entry(2), entry(5)]];
  const { state, logs } = await mounted();
  await logs.clear();
  assert.deepEqual(sequences(logs), []);
  assert.equal(logs.cleared.value, true, 'the page says why there is nothing');
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.deepEqual(sequences(logs), [5]);
  // 换筛选条件会重读，但清掉的不回来，没显示过的也一样
  state.level = 'DEBUG';
  await settle();
  assert.deepEqual(sequences(logs), [5]);
  await logs.reload();
  assert.deepEqual(sequences(logs), [1, 2, 5]);
  assert.equal(logs.cleared.value, false);
  assert.deepEqual(queries.map((query) => query.after), [0, undefined, 4, 4, 0]);
});

test('clearing works from what was shown when the newest entry can not be asked for', async () => {
  answers = [[entry(1), entry(2)], new Error('gone'), [entry(3)]];
  const { logs } = await mounted();
  await logs.clear();
  mock.timers.tick(meta.POLL_MS);
  await settle();
  assert.deepEqual([sequences(logs), queries.at(-1).after], [[3], 2]);
});

test('a page nobody looks at does not read, and catches up when it is shown again', async (context) => {
  answers = [[entry(1)], [entry(2)]];
  const { logs } = await mounted();
  let hidden = true;
  context.mock.getter(dom.window.Document.prototype, 'hidden', () => hidden);
  mock.timers.tick(meta.POLL_MS * 5);
  await settle();
  assert.equal(queries.length, 1);
  hidden = false;
  document.dispatchEvent(new dom.window.Event('visibilitychange'));
  await settle();
  assert.deepEqual(sequences(logs), [1, 2]);
});

test('the log is not read while it is paused, and not after the page is left', async () => {
  answers = [[entry(1)], [entry(2)]];
  const { logs } = await mounted();
  logs.live.value = false;
  await settle();
  mock.timers.tick(meta.RETRY_MS * 3);
  await settle();
  assert.equal(queries.length, 1);
  logs.live.value = true;
  await settle();
  assert.deepEqual(sequences(logs), [1, 2]);
  app.unmount();
  app = undefined;
  mock.timers.tick(meta.RETRY_MS * 3);
  await settle();
  assert.equal(queries.length, 2);
});

/* ---------- 审计的读取 ---------- */

const everyone = () => ({ plugin: '', source: '', outcome: '', q: '' });
const ids = (audit) => audit.rows.value.map((item) => item.id);
const page = (from) => Array.from({ length: meta.PAGE }, (_, index) => row({ id: from - index }));

test('the audit is read from its newest row, and further back on request', async () => {
  answers = [page(300), page(200), [row({ id: 100 })]];
  const { read: audit } = await reading(everyone(), meta.usePluginAudit);
  assert.deepEqual([audit.rows.value.length, audit.more.value, audit.state.value], [meta.PAGE, true, 'ready']);
  await audit.loadMore();
  await audit.loadMore();
  assert.deepEqual([audit.rows.value.length, audit.more.value], [2 * meta.PAGE + 1, false]);
  assert.deepEqual(queries.map((query) => query.before), [0, 201, 101]);
});

test('rows of another filter do not stay when the new one can not be read', async () => {
  answers = [[row({ id: 9 })], new Error('gone'), [row({ id: 8, outcome: 'DENIED' })]];
  const { state, read: audit } = await reading(everyone(), meta.usePluginAudit);
  state.outcome = 'DENIED';
  await settle();
  assert.deepEqual([ids(audit), audit.state.value, audit.error.value, audit.more.value], [[], 'error', 'gone', false]);
  await audit.refresh();
  assert.deepEqual([ids(audit), audit.state.value, audit.error.value], [[8], 'ready', '']);
});

test('a refresh that fails keeps the rows and says so', async () => {
  answers = [[row({ id: 9 })], new Error('gone')];
  const { read: audit } = await reading(everyone(), meta.usePluginAudit);
  await audit.refresh();
  assert.deepEqual([ids(audit), audit.state.value, audit.error.value], [[9], 'ready', 'gone']);
});

test('nothing older is fetched while the list is being read again', async () => {
  let answer;
  answers = [page(300), new Promise((resolve) => (answer = resolve))];
  const { state, read: audit } = await reading(everyone(), meta.usePluginAudit);
  state.source = 'MANAGEMENT';
  await settle();
  assert.deepEqual([audit.refreshing.value, audit.stale.value], [true, true], 'what is shown is of the filter before');
  await audit.loadMore();
  assert.equal(queries.length, 2);
  answer([row({ id: 400, source: 'MANAGEMENT' })]);
  await settle();
  assert.deepEqual([ids(audit), audit.refreshing.value, audit.stale.value], [[400], false, false]);
});

test('older rows that arrive after the filter was changed are dropped', async () => {
  let older;
  answers = [page(300), new Promise((resolve) => (older = resolve)), [row({ id: 7, pluginId: 'other' })]];
  const { state, read: audit } = await reading(everyone(), meta.usePluginAudit);
  const more = audit.loadMore();
  state.plugin = 'other';
  await settle();
  older(page(200));
  await more;
  assert.deepEqual([ids(audit), audit.loadingMore.value, audit.more.value], [[7], false, false]);
});

test('the audit is searched by the names of actions too', async () => {
  const { state } = await reading(everyone(), meta.usePluginAudit);
  state.q = ' 停止插件 ';
  await settle();
  assert.deepEqual([queries.at(-1).q, queries.at(-1).action], ['停止插件', 'STOP']);
});

test('older rows that can not be read say so where they were asked for', async () => {
  answers = [page(300), new Error('gone'), page(200)];
  const { read: audit } = await reading(everyone(), meta.usePluginAudit);
  await audit.loadMore();
  assert.deepEqual([audit.moreError.value, audit.error.value, audit.state.value, audit.more.value], ['gone', '', 'ready', true]);
  assert.equal(audit.rows.value.length, meta.PAGE);
  await audit.loadMore();
  assert.deepEqual([audit.moreError.value, audit.rows.value.length], ['', 2 * meta.PAGE]);
});

test('a call that is running is followed until it has a result', async () => {
  const requested = row({ id: 8, source: 'MANAGEMENT', action: 'STOP', actor: 'root-id', callId: 'call-a', outcome: 'REQUESTED', running: true });
  const stopped = { ...requested, id: 9, outcome: 'SUCCEEDED', running: undefined };
  answers = [[requested, row({ id: 7 })], new Error('gone'), [requested, row({ id: 7 })], [stopped, row({ id: 7 })]];
  const { read: audit } = await reading(everyone(), meta.usePluginAudit);
  const outcomes = [];
  for (let turn = 0; turn < 3; turn += 1) {
    mock.timers.tick(meta.FOLLOW_MS);
    await settle();
    outcomes.push([audit.rows.value[0].outcome, audit.rows.value.length, audit.error.value, audit.refreshing.value]);
  }
  assert.deepEqual(outcomes, [['REQUESTED', 2, '', false], ['REQUESTED', 2, '', false], ['SUCCEEDED', 2, '', false]]);
  mock.timers.tick(meta.FOLLOW_PLUGIN_MS * 3);
  await settle();
  assert.equal(queries.length, 4, 'and no longer');
});

test('a call of a plugin that stays open is asked for now and then, and not while nobody looks', async (context) => {
  const open = row({ id: 8, outcome: 'REQUESTED', callId: 'call-a', running: true });
  answers = [[open], [open], [open]];
  await reading(everyone(), meta.usePluginAudit);
  mock.timers.tick(meta.FOLLOW_PLUGIN_MS - 1);
  await settle();
  assert.equal(queries.length, 1);
  mock.timers.tick(1);
  await settle();
  assert.equal(queries.length, 2);
  context.mock.getter(dom.window.Document.prototype, 'hidden', () => true);
  mock.timers.tick(meta.FOLLOW_PLUGIN_MS * 4);
  await settle();
  assert.equal(queries.length, 2);
});

test('the page reads the audit again by itself without losing the older rows', async () => {
  answers = [page(300), page(200), [row({ id: 301, action: 'EGRESS' }), ...page(300).slice(0, meta.PAGE - 1)]];
  const { read: audit } = await reading(everyone(), meta.usePluginAudit);
  await audit.loadMore();
  await audit.renew();
  assert.deepEqual([ids(audit)[0], ids(audit).at(-1), audit.rows.value.length], [301, 101, 2 * meta.PAGE + 1]);
  assert.equal(new Set(ids(audit)).size, 2 * meta.PAGE + 1);
  assert.equal(audit.more.value, true);
});
