import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { crc32, deflateRawSync } from 'node:zlib';
import { build } from 'esbuild';
import { JSDOM } from 'jsdom';

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'https://test.example' });
globalThis.window = dom.window;
globalThis.document = dom.window.document;
globalThis.localStorage = dom.window.localStorage;
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });

// 面板的纯逻辑在内存里打包（它经 `@` 别名引用 i18n、格式化和链接工具）。
const compiled = await build({
  stdin: {
    contents: `export * from './src/components/workbuddy/workbuddyMeta'; export * from './src/components/workbuddy/importSources'; export { setLocale } from './src/i18n';`,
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
  SITES,
  DEFAULT_SITE,
  RPC_JSON_LIMIT,
  SETTINGS_LIMITS,
  DEFAULT_SETTINGS,
  siteLabel,
  redactSecrets,
  safeText,
  failureText,
  authLink,
  parseTime,
  toIso,
  relativeTime,
  pastTime,
  CLOCK_SKEW_MS,
  absoluteTime,
  formatCountdown,
  loginCountdown,
  loginEndedTitle,
  formatMinutes,
  accountStatusTag,
  accountStatusNote,
  needsAttention,
  accountActions,
  accountRows,
  formatAmount,
  creditsView,
  expiryView,
  pluginHealth,
  splitPluginNote,
  poolHoldOf,
  poolHoldTitle,
  poolHoldHint,
  lastSyncView,
  overviewStats,
  accountsNotice,
  unlistedCount,
  unlistedNote,
  syncMessage,
  importSiteParam,
  syncSummary,
  catalogFull,
  hostModelId,
  visibleItems,
  activityRows,
  levelLabel,
  settingsFieldOf,
  normalizeSettings,
  settingsEqual,
  validateSettings,
  cleanImportText,
  precheckImport,
  expandAccountEntries,
  normalizeImportResult,
  importSummary,
  IMPORT_FILE_MAX_BYTES,
  IMPORT_ZIP_MAX_BYTES,
  IMPORT_ZIP_MAX_ENTRIES,
  IMPORT_MAX_ACCOUNTS,
  IMPORT_BATCH_ACCOUNTS,
  IMPORT_BATCH_LIMIT,
  planFromText,
  planFromFile,
  readZipJsonFiles,
  fileLabel,
  entryUid,
  dedupeEntries,
  splitForRun,
  unsentAfter,
  mergePlans,
  emptyPlan,
  sourceLabel,
  batchText,
  planBatches,
  runImport,
  importRunSummary,
  hasAmbiguousWrapper,
  looksLikeWorkBuddyAccounts,
  isManagerFileName,
  PASTE_MAX_CHARS,
  normalizeAccount,
  normalizeLogin,
  normalizeState,
  normalizeSyncResult,
  pendingLogins,
} = meta;

const MINUTE = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;
const NOW = Date.parse('2026-11-10T12:00:00Z');
const at = (offsetMs) => new Date(NOW + offsetMs).toISOString();
const HAN = /\p{Script=Han}/u;

/** 一个字段齐全的账号（线上形态）；overrides 覆盖其中几项 */
function wireAccount(overrides = {}) {
  return {
    accountId: 'wb-1001',
    uid: '1001',
    nickname: '小明',
    site: 'cn',
    realm: 'cn',
    enterprise: false,
    status: 'ok',
    statusNote: '',
    expiresAt: at(3 * DAY),
    lastRefreshAt: at(-2 * HOUR),
    lastUsedAt: at(-5 * MINUTE),
    credits: { remaining: 1250, total: 5000, checkedAt: at(-10 * MINUTE) },
    models: 12,
    hostRegistered: true,
    ...overrides,
  };
}

test('every site has a label in both languages and the default is the domestic site', () => {
  assert.deepEqual(SITES, ['cn', 'intl', 'workbuddy']);
  assert.equal(DEFAULT_SITE, 'cn');
  setLocale('zh-CN');
  assert.deepEqual(SITES.map(siteLabel), ['国内站', '官方国际站', '旧桌面端国际版']);
  assert.equal(siteLabel('mars'), 'mars', 'an unknown site is shown as it came');
  assert.equal(siteLabel(''), '—');
  setLocale('en-US');
  assert.deepEqual(SITES.map(siteLabel), [
    'China site',
    'Official international site',
    'Legacy desktop international edition',
  ]);
  setLocale('zh-CN');
});

test('account status maps to a tag, a hint and the actions that make sense for it', () => {
  setLocale('zh-CN');
  assert.deepEqual(accountStatusTag('ok'), { type: 'success', label: '正常' });
  assert.deepEqual(accountStatusTag('expiring'), { type: 'warning', label: '即将过期' });
  assert.deepEqual(accountStatusTag('reauth'), { type: 'danger', label: '需要重新登录' });
  assert.deepEqual(accountStatusTag('error'), { type: 'danger', label: '异常' });
  assert.deepEqual(accountStatusTag('unregistered'), { type: 'warning', label: '未登记' });
  assert.deepEqual(accountStatusTag('paused'), { type: 'info', label: 'paused' }, 'an unknown status is neutral');
  assert.equal(accountStatusTag('').label, '未知');

  // 插件给的说明优先；没有时 expiring / reauth / unregistered 有固定的一句，ok 和 error 没有
  assert.equal(accountStatusNote({ status: 'error', statusNote: '余额接口返回 500' }), '余额接口返回 500');
  assert.match(accountStatusNote({ status: 'reauth', statusNote: '' }), /重新登录/);
  assert.match(accountStatusNote({ status: 'unregistered', statusNote: '' }), /重新登记/);
  assert.match(accountStatusNote({ status: 'expiring', statusNote: '' }), /到期/);
  assert.equal(accountStatusNote({ status: 'ok', statusNote: '' }), '');
  assert.equal(accountStatusNote({ status: 'error', statusNote: '' }), '');

  assert.deepEqual(['ok', 'expiring', 'reauth', 'error', 'unregistered'].map(needsAttention), [
    false,
    false,
    true,
    true,
    true,
  ]);

  // 重新登记只给未登记的；刷新令牌失效的账号刷新没有意义，只能重新登录
  assert.deepEqual(accountActions('ok'), { refresh: true, check: true, register: false, relogin: false });
  assert.deepEqual(accountActions('unregistered'), { refresh: true, check: true, register: true, relogin: false });
  assert.deepEqual(accountActions('reauth'), { refresh: false, check: true, register: false, relogin: true });
  assert.deepEqual(accountActions('error'), { refresh: true, check: true, register: false, relogin: false });
});

test('the plugin state is one of running, host unsupported or not registered, with the plugin note', () => {
  setLocale('zh-CN');
  const running = pluginHealth({ version: '1.0.0', sdkVersion: '1', hostSupport: true, registered: true, note: '' });
  assert.equal(running.tone, 'on');
  assert.equal(running.headline, '运行中');
  assert.equal(running.detail, '已向宿主注册');
  assert.equal(
    pluginHealth({ version: '', sdkVersion: '', hostSupport: true, registered: true, note: '4 个账号在线' }).detail,
    '4 个账号在线',
  );

  const old = pluginHealth({ version: '', sdkVersion: '', hostSupport: false, registered: false, note: '宿主 0.9 没有扩展点' });
  assert.equal(old.tone, 'bad');
  assert.equal(old.headline, '宿主版本不支持');
  assert.equal(old.detail, '宿主 0.9 没有扩展点', 'the note from the plugin is shown as is');
  assert.match(pluginHealth({ version: '', sdkVersion: '', hostSupport: false, registered: false, note: '' }).detail, /升级宿主/);

  const idle = pluginHealth({ version: '', sdkVersion: '', hostSupport: true, registered: false, note: '' });
  assert.equal(idle.tone, 'warn');
  assert.equal(idle.headline, '未向宿主注册');
  // 宿主不支持比没注册更根本：两者都为假时按宿主不支持说
  assert.equal(pluginHealth({ version: '', sdkVersion: '', hostSupport: false, registered: false, note: '' }).tone, 'bad');
});

test('a pool hold is a warning of its own (read from plugin.hold, or from the note of an older plugin) and the rest of the note stays the detail', () => {
  setLocale('zh-CN');
  const info = (note, overrides = {}) => ({ version: '1.0.0', sdkVersion: '1.1', hostSupport: true, registered: true, note, hold: null, ...overrides });

  // 没有暂停：和以前一样
  assert.deepEqual(splitPluginNote(''), { hold: null, rest: '' });
  assert.equal(pluginHealth(info('')).hold, null);
  assert.equal(pluginHealth(info('')).tone, 'on');

  // 暂停派发：不亮绿灯（插件在运行，但没有请求会派给它）；暂停那一句只在提示里说一遍，不再出现在说明里
  // （这一段是早期插件的写法：没有 plugin.hold，只有 note 里那一句话；下面再测 plugin.hold）
  const held = pluginHealth(info('上游限制了账号，派发已暂停 30 分钟'));
  assert.deepEqual(held.hold, { minutes: 30 });
  assert.equal(held.tone, 'warn');
  assert.equal(held.headline, '运行中');
  assert.equal(held.detail, '已向宿主注册');
  assert.equal(poolHoldTitle(held.hold), '上游限制了账号，派发已暂停 30 分钟');
  // 被限制的账号提前恢复只有三条路：重新登录、导入新凭证、检查余额成功；刷新令牌不在其中（插件不再因为刷新成功解除限制）
  assert.match(poolHoldHint(), /不派请求，到期自动恢复.*重新登录、导入新凭证，或检查余额成功，才能提前恢复/);
  assert.ok(!poolHoldHint().includes('刷新'), 'refreshing the token no longer lifts a restriction');
  assert.deepEqual(pluginHealth(info('上游限制了账号，派发已暂停 1 分钟')).hold, { minutes: 1 });

  // 暂停那一句后面跟着网关没能注册的原因：原因留在说明里
  const both = pluginHealth(info('上游限制了账号，派发已暂停 20 分钟；厂商名 WorkBuddy 已经被别的插件占用', { registered: false }));
  assert.deepEqual(both.hold, { minutes: 20 });
  assert.equal(both.headline, '未向宿主注册');
  assert.equal(both.tone, 'warn');
  assert.equal(both.detail, '厂商名 WorkBuddy 已经被别的插件占用');
  assert.equal(pluginHealth(info('上游限制了账号，派发已暂停 20 分钟；宿主 0.9 没有扩展点', { hostSupport: false, registered: false })).tone, 'bad');

  // plugin.hold 在就以它为准：秒数向上取整成分钟（至少 1），不靠解析中文；note 里那一句不在、不一致、认不出来都不影响
  const withHold = (seconds, note = '', overrides = {}) => pluginHealth(info(note, { hold: { remainingSeconds: seconds }, ...overrides }));
  assert.deepEqual(withHold(1800).hold, { minutes: 30 }, 'the note may be empty');
  assert.deepEqual(withHold(1200).hold, { minutes: 20 });
  assert.deepEqual([3600, 61, 60, 59, 30, 1].map((seconds) => withHold(seconds).hold.minutes), [60, 2, 1, 1, 1, 1]);
  assert.deepEqual(withHold(90, '上游限制了账号，派发已暂停 30 分钟').hold, { minutes: 2 }, 'the seconds win over the number in the note');
  assert.equal(withHold(1800).tone, 'warn');
  assert.equal(withHold(1800).detail, '已向宿主注册');
  assert.equal(withHold(1800, '上游限制了账号，派发已暂停 30 分钟').detail, '已向宿主注册', 'the hold sentence is not repeated in the detail');
  const reason = withHold(1800, '上游限制了账号，派发已暂停 30 分钟；厂商名 WorkBuddy 已经被别的插件占用', { registered: false });
  assert.deepEqual([reason.hold, reason.headline, reason.detail], [{ minutes: 30 }, '未向宿主注册', '厂商名 WorkBuddy 已经被别的插件占用']);
  assert.equal(withHold(1800, '厂商名 WorkBuddy 已经被别的插件占用', { registered: false }).detail, '厂商名 WorkBuddy 已经被别的插件占用', 'a note without the hold sentence is all detail');
  assert.equal(withHold(1800, 'reworded by a later plugin').detail, 'reworded by a later plugin', 'an unrecognised wording is kept, not lost');
  assert.deepEqual(poolHoldOf({ note: '', hold: { remainingSeconds: 120 } }), { hold: { minutes: 2 }, rest: '' });
  // plugin.hold 不是正的有限数：当作没有，退回解析 note（早期插件）
  for (const bad of [0, -5, Number.NaN, Infinity, '30', null, undefined]) {
    assert.equal(pluginHealth(info('', { hold: { remainingSeconds: bad } })).hold, null, String(bad));
    assert.deepEqual(pluginHealth(info('上游限制了账号，派发已暂停 7 分钟', { hold: { remainingSeconds: bad } })).hold, { minutes: 7 }, String(bad));
  }
  assert.deepEqual(pluginHealth({ version: '', sdkVersion: '', hostSupport: true, registered: true, note: '上游限制了账号，派发已暂停 9 分钟' }).hold, { minutes: 9 }, 'a plugin without the hold key at all');
  // normalizeState：读 plugin.hold（取整、封顶），读不懂就是没有
  assert.deepEqual(normalizeState({ plugin: { hold: { remainingSeconds: 1800 } } }).plugin.hold, { remainingSeconds: 1800 });
  assert.deepEqual(normalizeState({ plugin: { hold: { remainingSeconds: 90.7 } } }).plugin.hold, { remainingSeconds: 90 });
  assert.equal(normalizeState({ plugin: { hold: { remainingSeconds: 1e12 } } }).plugin.hold.remainingSeconds, 31_536_000);
  assert.equal(normalizeState({ plugin: {} }).plugin.hold, null);
  assert.equal(normalizeState(null).plugin.hold, null);
  for (const bad of [{}, { remainingSeconds: 0 }, { remainingSeconds: -1 }, { remainingSeconds: '30' }, { remainingSeconds: null }, { remainingSeconds: Number.NaN }, null, 5, 'x', []]) {
    assert.equal(normalizeState({ plugin: { hold: bad } }).plugin.hold, null, JSON.stringify(bad));
  }

  // 认不出来的（数字不对、前后多了字、不是第一句）照旧当普通说明，一个字不改，也没有暂停提示
  for (const note of [
    '上游限制了账号，派发已暂停 0 分钟',
    '上游限制了账号，派发已暂停 -5 分钟',
    '上游限制了账号，派发已暂停 分钟',
    '上游限制了账号，派发已暂停 12345 分钟',
    '上游限制了账号，派发已暂停 5 分钟了',
    '稍后：上游限制了账号，派发已暂停 5 分钟',
    '派发已暂停 5 分钟',
  ]) {
    assert.deepEqual(splitPluginNote(note), { hold: null, rest: note }, note);
    const health = pluginHealth(info(note));
    assert.equal(health.hold, null, note);
    assert.equal(health.detail, note, note);
  }

  // 英文界面里提示是面板自己的话，不是插件的中文
  setLocale('en-US');
  assert.equal(poolHoldTitle({ minutes: 30 }), 'Upstream restricted accounts; dispatch is paused for 30 min');
  assert.ok(!HAN.test(poolHoldHint()));
  assert.match(poolHoldHint(), /resumes by itself/);
  setLocale('zh-CN');

  // 总览：暂停提示放在最上面，用黄色的 el-alert，标题和说明都来自上面的函数，没有暂停就不画
  const overview = readFileSync('src/components/workbuddy/WorkBuddyOverview.vue', 'utf8');
  assert.match(overview, /<el-alert\s+v-if="health\.hold"\s+class="overview__hold"\s+type="warning"\s+show-icon\s+:closable="false"\s+:title="poolHoldTitle\(health\.hold\)"\s+:description="poolHoldHint\(\)"\s*\/>/);
  assert.ok(overview.indexOf('overview__hold') < overview.indexOf('overview__head'), 'the hold warning comes before the heading');
});

test('times are read from ISO strings, milliseconds or seconds and shown relative to now', () => {
  setLocale('zh-CN');
  assert.equal(parseTime('2026-11-10T12:00:00Z'), NOW);
  assert.equal(parseTime(NOW), NOW, 'milliseconds');
  assert.equal(parseTime(Math.floor(NOW / 1000)), Math.floor(NOW / 1000) * 1000, 'seconds');
  assert.equal(parseTime(String(NOW)), NOW, 'a number written as text');
  for (const bad of ['', '   ', 'yesterday', 0, -5, Number.NaN, Infinity, null, undefined, {}, [], true]) {
    assert.equal(parseTime(bad), null, String(bad));
  }
  assert.equal(toIso(NOW), '2026-11-10T12:00:00.000Z');
  assert.equal(toIso('garbage'), '');

  assert.equal(relativeTime(null, NOW), '—');
  assert.equal(relativeTime(at(-20_000), NOW), '刚刚');
  assert.equal(relativeTime(at(20_000), NOW), '1 分钟内');
  assert.equal(relativeTime(at(-5 * MINUTE), NOW), '5 分钟前');
  assert.equal(relativeTime(at(42 * MINUTE), NOW), '42 分钟后');
  assert.equal(relativeTime(at(-3 * HOUR), NOW), '3 小时前');
  assert.equal(relativeTime(at(5 * HOUR + 59 * MINUTE), NOW), '6 小时后', 'rounded to the nearest hour');
  assert.equal(relativeTime(at(-2 * DAY), NOW), '2 天前');
  assert.equal(relativeTime(at(30 * DAY), NOW), '30 天后');
  assert.match(relativeTime(at(200 * DAY), NOW), /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/, 'far away: the date');
  assert.match(absoluteTime(at(0)), /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
  assert.equal(absoluteTime(''), '', 'nothing to put in a tooltip');

  // 取整到最近的整数：刚签发、有效两小时的令牌读作「2 小时后」；到整点就进位，不写「60 分钟」
  assert.equal(relativeTime(at(2 * HOUR - 5000), NOW), '2 小时后');
  assert.equal(relativeTime(at(3 * DAY - 90_000), NOW), '3 天后');
  assert.equal(relativeTime(at(59 * MINUTE + 40_000), NOW), '1 小时后');
  assert.equal(relativeTime(at(-(59 * MINUTE + 40_000)), NOW), '1 小时前');
  assert.equal(relativeTime(at(-(HOUR + 29 * MINUTE)), NOW), '1 小时前');
  assert.equal(relativeTime(at(-(HOUR + 31 * MINUTE)), NOW), '2 小时前');
  assert.equal(relativeTime(at(23 * HOUR + 40 * MINUTE), NOW), '1 天后', 'rolls over into days');
  assert.equal(relativeTime(at(-(5 * MINUTE + 20_000)), NOW), '5 分钟前');
  assert.equal(relativeTime(at(-(5 * MINUTE + 40_000)), NOW), '6 分钟前');
  assert.equal(relativeTime(at(60_000), NOW), '1 分钟后');
  assert.equal(relativeTime(at(59_999), NOW), '1 分钟内');

  // 已经发生的事：两边时钟差几秒，不会被写成将来
  assert.equal(CLOCK_SKEW_MS, 120_000);
  assert.equal(pastTime(at(5000), NOW), '刚刚', 'a few seconds ahead is just now');
  assert.equal(pastTime(at(CLOCK_SKEW_MS), NOW), '刚刚', 'right at the tolerance');
  assert.equal(pastTime(at(CLOCK_SKEW_MS + 60_000), NOW), '3 分钟后', 'further ahead is shown as it is');
  assert.equal(pastTime(at(-5 * MINUTE), NOW), '5 分钟前');
  assert.equal(pastTime(at(-20_000), NOW), '刚刚');
  assert.equal(pastTime('', NOW), '—');
  assert.equal(pastTime('garbage', NOW), '—');

  setLocale('en-US');
  assert.equal(relativeTime(at(-5 * MINUTE), NOW), '5 min ago');
  assert.equal(relativeTime(at(42 * MINUTE), NOW), 'in 42 min');
  assert.equal(relativeTime(at(3 * DAY), NOW), 'in 3 d');
  assert.equal(relativeTime(at(20_000), NOW), 'Within a minute');
  setLocale('zh-CN');
});

test('the login countdown counts down to the expiry and never goes negative', () => {
  assert.equal(formatCountdown(0), '00:00');
  assert.equal(formatCountdown(-5000), '00:00');
  assert.equal(formatCountdown(Number.NaN), '00:00');
  assert.equal(formatCountdown(59_100), '01:00', 'rounds up so it reads 00:00 only when it is over');
  assert.equal(formatCountdown(272_000), '04:32');
  assert.equal(formatCountdown(HOUR + 2 * MINUTE + 3000), '1:02:03');

  const login = { expiresAt: at(5 * MINUTE) };
  assert.deepEqual(loginCountdown(login, NOW), { remainingMs: 5 * MINUTE, text: '05:00', over: false });
  assert.deepEqual(loginCountdown(login, NOW + 5 * MINUTE + 1000), { remainingMs: -1000, text: '00:00', over: true });
  assert.deepEqual(loginCountdown({ expiresAt: '' }, NOW), { remainingMs: null, text: '—', over: false });

  setLocale('zh-CN');
  assert.equal(loginEndedTitle('failed'), '登录失败');
  assert.equal(loginEndedTitle('expired'), '登录已过期');
  assert.equal(loginEndedTitle('cancelled'), '登录已取消');
  assert.equal(loginEndedTitle('anything else'), '登录失败');
});

test('token expiry reads as a relative time and turns into expired once past', () => {
  setLocale('zh-CN');
  assert.deepEqual(expiryView('', NOW), { text: '—', absolute: '', expired: false });
  const later = expiryView(at(3 * DAY), NOW);
  assert.equal(later.text, '3 天后');
  assert.equal(later.expired, false);
  assert.match(later.absolute, /^\d{4}-/);
  const gone = expiryView(at(-HOUR), NOW);
  assert.equal(gone.text, '已过期');
  assert.equal(gone.expired, true);
  assert.equal(expiryView(at(0), NOW).expired, true, 'exactly now counts as expired');
});

test('credits show remaining over total, how full the meter is and when the number was checked', () => {
  setLocale('zh-CN');
  assert.equal(creditsView(null, NOW), null, 'never checked');
  const ok = creditsView({ remaining: 1250, total: 5000, checkedAt: at(-10 * MINUTE) }, NOW);
  assert.equal(ok.text, '1,250 / 5,000');
  assert.equal(ok.ratio, 0.25);
  assert.equal(ok.tone, 'ok');
  assert.equal(ok.checkedText, '10 分钟前');
  assert.match(ok.checkedAbsolute, /^\d{4}-/);

  assert.equal(creditsView({ remaining: 400, total: 5000, checkedAt: '' }, NOW).tone, 'low', 'under a tenth');
  assert.equal(creditsView({ remaining: 500, total: 5000, checkedAt: '' }, NOW).tone, 'low', 'a tenth exactly');
  assert.equal(creditsView({ remaining: 501, total: 5000, checkedAt: '' }, NOW).tone, 'ok');
  assert.equal(creditsView({ remaining: 0, total: 5000, checkedAt: '' }, NOW).tone, 'empty');
  assert.equal(creditsView({ remaining: -3, total: 5000, checkedAt: '' }, NOW).tone, 'empty');
  assert.equal(creditsView({ remaining: 9000, total: 5000, checkedAt: '' }, NOW).ratio, 1, 'the meter never overflows');
  const open = creditsView({ remaining: 88.456, total: 0, checkedAt: '' }, NOW);
  assert.equal(open.text, '88.46', 'without a total only the remainder is shown, to two decimals');
  assert.equal(open.ratio, null);
  assert.equal(creditsView({ remaining: 5, total: 10, checkedAt: '' }, NOW).checkedText, '—');

  assert.equal(formatAmount(1234567.891), '1,234,567.89');
  assert.equal(formatAmount(Number.NaN), '—');
});

test('minutes are written as days, hours or minutes', () => {
  setLocale('zh-CN');
  assert.equal(formatMinutes(15), '15 分钟');
  assert.equal(formatMinutes(90), '1 小时 30 分钟');
  assert.equal(formatMinutes(60), '1 小时');
  assert.equal(formatMinutes(360), '6 小时');
  assert.equal(formatMinutes(1234), '20 小时 34 分钟');
  assert.equal(formatMinutes(1440), '1 天');
  assert.equal(formatMinutes(1500), '1 天 1 小时');
  assert.equal(formatMinutes(10080), '7 天');
  assert.equal(formatMinutes(10081), '7 天 1 分钟');
  assert.equal(formatMinutes(0), '—');
  assert.equal(formatMinutes(0.4), '—');
  assert.equal(formatMinutes(-5), '—');
  assert.equal(formatMinutes(Number.NaN), '—');
  setLocale('en-US');
  assert.equal(formatMinutes(90), '1 hr 30 min');
  assert.equal(formatMinutes(1500), '1 d 1 hr');
  setLocale('zh-CN');
});

test('settings are checked against the plugin limits before they are sent', () => {
  setLocale('zh-CN');
  assert.deepEqual(DEFAULT_SETTINGS, {
    autoSync: true,
    syncIntervalMinutes: 360,
    refreshAheadMinutes: 60,
    loginProxyChannelId: '',
    allowDataUse: false,
  });
  assert.deepEqual(SETTINGS_LIMITS, {
    syncIntervalMinutes: { min: 15, max: 10080 },
    refreshAheadMinutes: { min: 5, max: 1440 },
  });
  const valid = validateSettings({ autoSync: true, syncIntervalMinutes: 360, refreshAheadMinutes: 60, loginProxyChannelId: '', allowDataUse: false });
  assert.deepEqual(valid, { value: DEFAULT_SETTINGS, errors: {} });

  // 边界上的值都合法，边界外一格都不合法
  for (const [field, min, max] of [
    ['syncIntervalMinutes', 15, 10080],
    ['refreshAheadMinutes', 5, 1440],
  ]) {
    const base = { autoSync: true, syncIntervalMinutes: 360, refreshAheadMinutes: 60, loginProxyChannelId: '', allowDataUse: false };
    assert.deepEqual(validateSettings({ ...base, [field]: min }).errors, {}, `${field} min`);
    assert.deepEqual(validateSettings({ ...base, [field]: max }).errors, {}, `${field} max`);
    for (const bad of [min - 1, max + 1, 0, -1, 1.5, Number.NaN, null, undefined, '', 'abc']) {
      const result = validateSettings({ ...base, [field]: bad });
      assert.equal(result.value, null, `${field}=${String(bad)}`);
      assert.deepEqual(Object.keys(result.errors), [field], `${field}=${String(bad)}`);
    }
  }
  assert.equal(
    validateSettings({ autoSync: true, syncIntervalMinutes: 10, refreshAheadMinutes: 60, loginProxyChannelId: '' }).errors.syncIntervalMinutes,
    '请输入 15 到 10080 之间的整数',
  );
  assert.equal(
    validateSettings({ autoSync: true, syncIntervalMinutes: 360, refreshAheadMinutes: 2000, loginProxyChannelId: '' }).errors.refreshAheadMinutes,
    '请输入 5 到 1440 之间的整数',
  );

  // 数字写成文字也认；通道 ID 要么空要么是 UUID，首尾空白去掉
  const typed = validateSettings({ autoSync: false, syncIntervalMinutes: '120', refreshAheadMinutes: ' 30 ', loginProxyChannelId: '  3f2b8c1e-7d44-4b0a-9a51-0c6e2f7d9a10 ', allowDataUse: true });
  assert.deepEqual(typed.value, {
    autoSync: false,
    syncIntervalMinutes: 120,
    refreshAheadMinutes: 30,
    loginProxyChannelId: '3f2b8c1e-7d44-4b0a-9a51-0c6e2f7d9a10',
    allowDataUse: true,
  });
  assert.equal(validateSettings({ ...valid.value, loginProxyChannelId: '3F2B8C1E-7D44-4B0A-9A51-0C6E2F7D9A10' }).errors.loginProxyChannelId, undefined, 'upper case is fine');
  for (const bad of ['not-a-uuid', '3f2b8c1e7d444b0a9a510c6e2f7d9a10', '3f2b8c1e-7d44-4b0a-9a51-0c6e2f7d9a1', 'x'.repeat(36)]) {
    const result = validateSettings({ ...valid.value, loginProxyChannelId: bad });
    assert.equal(result.value, null, bad);
    assert.equal(result.errors.loginProxyChannelId, '通道 ID 应是 UUID，或者留空', bad);
  }
  // 只有 true 才算开：别的值不会悄悄变成开
  assert.equal(validateSettings({ ...valid.value, autoSync: 'yes' }).value.autoSync, false);

  // 同时错几项就都报
  const several = validateSettings({ autoSync: true, syncIntervalMinutes: 1, refreshAheadMinutes: 1, loginProxyChannelId: 'zzz' });
  assert.deepEqual(Object.keys(several.errors).sort(), ['loginProxyChannelId', 'refreshAheadMinutes', 'syncIntervalMinutes']);

  assert.equal(settingsFieldOf('syncIntervalMinutes'), 'syncIntervalMinutes');
  assert.equal(settingsFieldOf('autoSync'), 'autoSync');
  assert.equal(settingsFieldOf('text'), null);
  assert.equal(settingsFieldOf(undefined), null);

  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS }), true);
  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS, autoSync: false }), false);
  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS, syncIntervalMinutes: 361 }), false);
  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS, loginProxyChannelId: ' ' }), true, 'whitespace is not a change');
  assert.equal(
    settingsEqual({ ...DEFAULT_SETTINGS, loginProxyChannelId: 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE' }, { ...DEFAULT_SETTINGS, loginProxyChannelId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee' }),
    true,
    'a UUID is case-insensitive and the plugin stores it in lower case, so typing it in capitals is not an unsaved change',
  );
  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS, syncIntervalMinutes: Number.NaN }), false);

  assert.deepEqual(normalizeSettings(null), DEFAULT_SETTINGS);
  assert.deepEqual(normalizeSettings({ autoSync: false, syncIntervalMinutes: 90, refreshAheadMinutes: 'x', loginProxyChannelId: ' abc ' }), {
    autoSync: false,
    syncIntervalMinutes: 90,
    refreshAheadMinutes: 60,
    loginProxyChannelId: 'abc',
    allowDataUse: false,
  });
});

test('letting the upstream use requests for optimization is off unless an administrator turned it on', () => {
  setLocale('zh-CN');
  // 默认关：网关转发的是别人的提示词，拿不准就按私有
  assert.equal(DEFAULT_SETTINGS.allowDataUse, false);
  assert.equal(normalizeSettings(null).allowDataUse, false);
  assert.equal(normalizeSettings({}).allowDataUse, false, 'missing');
  assert.equal(normalizeState({ settings: { autoSync: false } }).settings.allowDataUse, false, 'an older plugin that does not send it');
  for (const odd of [false, 'true', 'yes', 'on', 1, null, [], {}]) {
    assert.equal(normalizeSettings({ allowDataUse: odd }).allowDataUse, false, String(odd));
  }
  assert.equal(normalizeSettings({ allowDataUse: true }).allowDataUse, true);
  assert.equal(normalizeState({ settings: { allowDataUse: true } }).settings.allowDataUse, true);
  // 与 autoSync 相反：autoSync 没写算开，allowDataUse 没写算关
  assert.equal(normalizeSettings({}).autoSync, true);

  const base = { autoSync: true, syncIntervalMinutes: 360, refreshAheadMinutes: 60, loginProxyChannelId: '' };
  assert.equal(validateSettings(base).value.allowDataUse, false, 'left out: private');
  assert.equal(validateSettings({ ...base, allowDataUse: true }).value.allowDataUse, true);
  for (const odd of [false, undefined, null, 'true', 'yes', 'on', 1]) {
    assert.equal(validateSettings({ ...base, allowDataUse: odd }).value.allowDataUse, false, String(odd));
  }
  assert.equal(validateSettings({ ...base, syncIntervalMinutes: 1, allowDataUse: true }).value, null, 'nothing is sent while another field is wrong');

  // 开关一动就是未保存的修改；插件报的 field 能落到这个开关上
  assert.equal(settingsEqual(DEFAULT_SETTINGS, { ...DEFAULT_SETTINGS, allowDataUse: true }), false);
  assert.equal(settingsEqual({ ...DEFAULT_SETTINGS, allowDataUse: true }, { ...DEFAULT_SETTINGS, allowDataUse: true }), true);
  assert.equal(settingsFieldOf('allowDataUse'), 'allowDataUse');

  // 文案有英文翻译，开关在单独的「隐私」组里（排在日程类设置之后），标签就是约定的那句
  const english = JSON.parse(readFileSync('src/i18n/en.json', 'utf8'));
  for (const key of ['隐私', '允许 WorkBuddy 将请求用于模型优化', '打开后，所有用户的请求内容都会交给上游用于模型优化；涉及隐私，没想清楚请保持关闭。']) {
    assert.ok(english[key]?.trim() && !HAN.test(english[key]), `no English translation for: ${key}`);
  }
  const form = readFileSync('src/components/workbuddy/SettingsSection.vue', 'utf8');
  const group = form.indexOf('class="privacy"');
  assert.ok(group > 0, 'a group of its own');
  assert.ok(form.indexOf('v-model="draft.allowDataUse"') > group, 'the switch is inside the privacy group');
  for (const model of ['draft.autoSync', 'draft.syncIntervalMinutes', 'draft.refreshAheadMinutes', 'draft.loginProxyChannelId']) {
    assert.ok(form.indexOf(`v-model="${model}"`) < group, `${model} stays with the scheduling fields`);
  }
  assert.match(form, /<strong>\{\{ t\('允许 WorkBuddy 将请求用于模型优化'\) \}\}<\/strong>/, 'the visible label');
  assert.match(form, /<h4[^>]*>\{\{ t\('隐私'\) \}\}<\/h4>/, 'the group title');
});

test('pasted credentials are pre-checked without ever echoing them', () => {
  setLocale('zh-CN');
  const nested = JSON.stringify({ auth: { accessToken: 'AAA', refreshToken: 'BBB', expiresAt: 1790000000, domain: 'x', realm: 'cn' }, account: { uid: '7', nickname: 'a' } });
  const flat = JSON.stringify({ accessToken: 'AAA', refreshToken: 'BBB', uid: '7' });

  assert.deepEqual(precheckImport(nested), { ok: true, count: 1, error: '', warnings: [] });
  assert.deepEqual(precheckImport(flat), { ok: true, count: 1, error: '', warnings: [] });
  assert.deepEqual(precheckImport(`[${nested},${flat}]`), { ok: true, count: 2, error: '', warnings: [] });
  assert.equal(precheckImport(`﻿  ${nested}\n`).ok, true, 'a BOM and surrounding whitespace are fine');
  assert.equal(precheckImport(JSON.stringify({ refresh_token: 'x' })).warnings.length, 0, 'snake case counts as a token field');
  // WorkBuddy Manager 导出的 {"accounts":[…]} 外壳也认，外壳里的项和数组里的项一样检查、一样数
  assert.deepEqual(precheckImport(JSON.stringify({ accounts: [JSON.parse(nested), JSON.parse(flat)] })), { ok: true, count: 2, error: '', warnings: [] });
  assert.equal(precheckImport('{"accounts":[]}').error, '数组是空的');
  assert.equal(precheckImport(JSON.stringify({ accounts: [JSON.parse(nested), 5] })).error, '第 2 项不是对象');
  // accounts 不是数组就不是外壳：整个对象是一个账号
  assert.deepEqual(precheckImport('{"accounts":"x","accessToken":"a"}'), { ok: true, count: 1, error: '', warnings: [] });
  assert.deepEqual(expandAccountEntries({ accounts: [1, 2] }), [1, 2]);
  assert.deepEqual(expandAccountEntries([{ a: 1 }]), [{ a: 1 }]);
  assert.deepEqual(expandAccountEntries({ accounts: 'x' }), [{ accounts: 'x' }]);
  assert.deepEqual(expandAccountEntries(null), [null]);

  const fail = (text) => {
    const result = precheckImport(text);
    assert.equal(result.ok, false, text);
    assert.equal(result.count, 0);
    return result.error;
  };
  assert.equal(fail(''), '请粘贴凭证 JSON');
  assert.equal(fail('  \n '), '请粘贴凭证 JSON');
  assert.match(fail('{"accessToken": "abc"'), /不是有效的 JSON/);
  assert.match(fail('{"a":1}\n{"b":2}'), /数组/, 'several objects must be wrapped in an array');
  assert.equal(fail('[]'), '数组是空的');
  assert.equal(fail('"just a string"'), '应当是一个对象，或由对象组成的数组');
  assert.equal(fail('123'), '应当是一个对象，或由对象组成的数组');
  assert.equal(fail('null'), '应当是一个对象，或由对象组成的数组');
  assert.equal(fail(`[${nested},42]`), '第 2 项不是对象', 'items are counted from 1 for people');
  assert.equal(fail(`[${nested},null]`), '第 2 项不是对象');
  assert.equal(fail(`[[${nested}]]`), '第 1 项不是对象');

  // 缺令牌字段不挡导入（令牌的写法由插件认），只提醒；提醒不超过 3 条
  const noToken = precheckImport(JSON.stringify([{ uid: '1' }, { uid: '2' }, { uid: '3' }, { uid: '4' }, { auth: { accessToken: '  ' } }]));
  assert.equal(noToken.ok, true);
  assert.equal(noToken.count, 5);
  assert.equal(noToken.warnings.length, 3);
  assert.equal(noToken.warnings[0], '第 1 项里没找到令牌字段，插件可能会跳过它');

  // 不回显：不管错在哪，错误和提醒里都没有粘贴内容的任何片段
  const secret = 'SECRET-TOKEN-VALUE-ABCDEF1234567890';
  for (const text of [`{"accessToken":"${secret}"`, `[{"accessToken":"${secret}"}, 7]`, `{"note":"${secret}"}`, `"${secret}"`, `${secret}`]) {
    const result = precheckImport(text);
    const shown = [result.error, ...result.warnings].join('|');
    assert.ok(!shown.includes('SECRET'), `${text} -> ${shown}`);
  }

  assert.equal(cleanImportText('﻿  {"a":1}  \n'), '{"a":1}');
});

test('the pre-check no longer refuses a big paste: the size is handled by sending it in batches', () => {
  setLocale('zh-CN');
  assert.equal(RPC_JSON_LIMIT, 65536);
  const account = (n) => ({
    auth: { accessToken: `AT-${n}-${'x'.repeat(1500)}`, refreshToken: `RT-${n}-${'y'.repeat(800)}`, expiresAt: 1790000000, domain: 'www.codebuddy.cn', realm: 'cn' },
    account: { uid: `u-${n}`, nickname: `昵称${n}` },
  });
  const text = JSON.stringify(Array.from({ length: 100 }, (_, n) => account(n)));
  assert.ok(text.length > RPC_JSON_LIMIT * 3, 'far over what one call can carry');
  assert.deepEqual(precheckImport(text), { ok: true, count: 100, error: '', warnings: [] });
});

/* ---------- 导入来源：文件、压缩包、粘贴（WorkBuddy Manager 的导入方式） ---------- */

/** WorkBuddy Manager 的 write_auth_file 写出来的账号文件（再加上它的设备标识） */
const managerFile = (uid, extra = {}) => ({
  account: { uid, enterpriseId: 'ent', nickname: `号${uid}` },
  auth: { accessToken: `AT-${uid}`, refreshToken: `RT-${uid}`, expiresAt: 1790000000, domain: 'copilot.tencent.com', realm: 'cn' },
  device_token: `DEVICE-${uid}`,
  ...extra,
});

/** 浏览器 File 的替身：只有导入用得到的三样 */
function asFile(name, content, size) {
  const bytes = content instanceof Uint8Array ? content : new TextEncoder().encode(content);
  return {
    name,
    size: size ?? bytes.length,
    arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
  };
}

/** 手工拼一个 zip：method 8 = deflate，0 = 存储；declaredSize 可以撒谎，rawBody 可以放坏数据，flags 可以标成加密 */
function makeZip(entries) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.name, 'utf8');
    const raw = Buffer.from(entry.data ?? '');
    const method = entry.method ?? 8;
    const body = entry.rawBody ?? (method === 8 ? deflateRawSync(raw) : raw);
    const crc = crc32(raw);
    const flags = entry.flags ?? 0x800;
    const declared = entry.declaredSize ?? raw.length;
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(flags, 6);
    local.writeUInt16LE(method, 8);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(body.length, 18);
    local.writeUInt32LE(declared, 22);
    local.writeUInt16LE(name.length, 26);
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(flags, 8);
    central.writeUInt16LE(method, 10);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(body.length, 20);
    central.writeUInt32LE(declared, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt32LE(offset, 42);
    locals.push(local, name, body);
    centrals.push(central, name);
    offset += 30 + name.length + body.length;
  }
  const directory = Buffer.concat(centrals);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  return new Uint8Array(Buffer.concat([...locals, directory, end]));
}

const hasPython = spawnSync('python3', ['--version']).status === 0;

/** 用 Python 的 zipfile 打包：WorkBuddy Manager 导出 accounts.zip 用的就是它 */
function pythonZip(files) {
  const script = [
    'import io, json, sys, zipfile',
    'files = json.loads(sys.stdin.read())',
    'out = io.BytesIO()',
    "with zipfile.ZipFile(out, mode='w', compression=zipfile.ZIP_DEFLATED) as archive:",
    '    for name, data in files.items():',
    '        archive.writestr(name, data)',
    'sys.stdout.buffer.write(out.getvalue())',
  ].join('\n');
  return new Uint8Array(execFileSync('python3', ['-I', '-c', script], { input: JSON.stringify(files), maxBuffer: 64 * 1024 * 1024 }));
}

test('a pasted text or an uploaded .json is split into accounts: one object, an array, or the accounts wrapper; a bad item only skips itself', () => {
  setLocale('zh-CN');
  const single = planFromText('a.json', JSON.stringify(managerFile('1')));
  assert.deepEqual(single.entries.map((e) => [e.source, e.position, e.count]), [['a.json', 0, 1]]);
  assert.deepEqual(single.problems, []);

  const array = planFromText('b.json', JSON.stringify([managerFile('1'), managerFile('2')]));
  assert.deepEqual(array.entries.map((e) => [e.position, e.count]), [[0, 2], [1, 2]]);

  const wrapped = planFromText('c.json', JSON.stringify({ accounts: [managerFile('1'), 7, managerFile('3')] }));
  assert.equal(wrapped.entries.length, 2);
  assert.deepEqual(wrapped.problems, [{ source: 'c.json', position: 1, count: 3, reason: '这一项不是对象' }]);
  assert.deepEqual(wrapped.entries.map((e) => e.position), [0, 2], 'positions are the ones inside the file, so a skip can be pointed at');

  // 整份内容的问题没有位置
  for (const [raw, reason] of [['', '内容是空的'], ['  \n', '内容是空的'], ['{not json', '文件格式无效'], ['[]', '里面没有账号'], ['{"accounts":[]}', '里面没有账号']]) {
    const plan = planFromText('x.json', raw);
    assert.deepEqual(plan.entries, [], raw);
    assert.deepEqual(plan.problems.map((p) => [p.position, p.reason]), [[null, reason]], raw);
  }
  assert.equal(planFromText('bom.json', `\uFEFF${JSON.stringify(managerFile('1'))}`).entries.length, 1, 'a BOM is fine');

  assert.equal(sourceLabel({ source: 'a.json', position: 0, count: 1 }), 'a.json');
  assert.equal(sourceLabel({ source: 'a.json', position: null, count: 5 }), 'a.json');
  assert.equal(sourceLabel({ source: 'a.json', position: 1, count: 3 }), 'a.json · 第 2 项');
});

test('the device token of a Manager file never leaves the page, and nothing a problem says carries a token', () => {
  setLocale('zh-CN');
  const text = JSON.stringify([managerFile('1', { proxy: 'route-a', weight: 3, credits: 1000 }), { deviceToken: 'DEVICE-X', accessToken: 'AT-SECRET-BODY', uid: '2' }, 'AT-SECRET-STRING']);
  const plan = planFromText('m.json', text);
  assert.equal(plan.entries.length, 2);
  for (const entry of plan.entries) {
    assert.ok(!('device_token' in entry.value) && !('deviceToken' in entry.value), 'the device token is dropped');
  }
  assert.equal(plan.entries[0].value.proxy, 'route-a', 'the other extras are left for the plugin to ignore');
  assert.ok(!batchText(plan.entries).includes('DEVICE'), 'and it is not in what is sent');
  assert.ok(batchText(plan.entries).includes('AT-1'), 'the credentials themselves are');
  const shown = JSON.stringify(plan.problems);
  assert.ok(!shown.includes('SECRET') && !shown.includes('DEVICE'), shown);
});

test('a chosen file: .json (also .json.disabled) is read, anything else is refused with the reason, and a bad file never throws', async () => {
  setLocale('zh-CN');
  const body = JSON.stringify(managerFile('1'));
  assert.equal((await planFromFile(asFile('workbuddy-1.json', body))).entries.length, 1);
  assert.equal((await planFromFile(asFile('workbuddy-2.json.disabled', body))).entries.length, 1);
  assert.equal((await planFromFile(asFile('UPPER.JSON', body))).entries.length, 1);
  assert.equal((await planFromFile(asFile('bom.json', new Uint8Array([0xef, 0xbb, 0xbf, ...new TextEncoder().encode(body)])))).entries.length, 1);

  for (const name of ['result.pdf', '1.svg', 'notes.txt', 'accounts', 'a.json.bak']) {
    const plan = await planFromFile(asFile(name, 'x'));
    assert.deepEqual(plan.entries, [], name);
    assert.equal(plan.problems[0].reason, '只支持 .json 文件，或 WorkBuddy Manager 导出的 .zip 包', name);
  }

  // 声称太大的不读；声称很小、实际很大的读到才知道
  let read = false;
  const big = { name: 'big.json', size: IMPORT_FILE_MAX_BYTES + 1, arrayBuffer: async () => { read = true; return new ArrayBuffer(0); } };
  assert.equal((await planFromFile(big)).problems[0].reason, '文件不能超过 2 MB');
  assert.equal(read, false);
  assert.equal((await planFromFile(asFile('liar.json', ' '.repeat(IMPORT_FILE_MAX_BYTES + 1), 10))).problems[0].reason, '文件不能超过 2 MB');
  assert.equal((await planFromFile(asFile('ok.json', ' '.repeat(IMPORT_FILE_MAX_BYTES - Buffer.byteLength(body)) + body))).entries.length, 1, 'exactly 2 MB is fine');

  // 读失败：只说读失败，不带系统给的任何细节
  const broken = { name: 'x.json', size: 5, arrayBuffer: async () => { throw new Error('C:\\private\\path boom'); } };
  const failed = await planFromFile(broken);
  assert.equal(failed.problems[0].reason, '读取文件失败');
  assert.ok(!JSON.stringify(failed).includes('private'));
  // 名字只用来显示：控制字符换成空格，太长截断
  assert.equal((await planFromFile(asFile('a\nb\u0000c.json', 'oops'))).problems[0].source, 'a b c.json');
  assert.ok((await planFromFile(asFile(`${'n'.repeat(300)}.pdf`, 'x'))).problems[0].source.length <= 120);
  assert.equal((await planFromFile(asFile('', body))).problems[0].reason, '只支持 .json 文件，或 WorkBuddy Manager 导出的 .zip 包');
});

test('an accounts.zip written the way WorkBuddy Manager writes it is read entry by entry', { skip: !hasPython }, async () => {
  setLocale('zh-CN');
  const files = Object.fromEntries(['a', 'b', 'c'].map((uid) => [`workbuddy-${uid}.json`, JSON.stringify(managerFile(uid))]));
  const plan = await planFromFile(asFile('accounts.zip', pythonZip(files)));
  assert.deepEqual(plan.problems, []);
  assert.deepEqual(plan.entries.map((e) => e.source), ['accounts.zip / workbuddy-a.json', 'accounts.zip / workbuddy-b.json', 'accounts.zip / workbuddy-c.json']);
  assert.deepEqual(plan.entries.map((e) => entryUid(e.value)), ['a', 'b', 'c']);
  assert.equal(plan.entries[1].value.auth.accessToken, 'AT-b');
  // 一个压缩包里一个文件里放数组也行；中文的文件名也行
  const mixed = await planFromFile(asFile('x.zip', pythonZip({ '号.json': JSON.stringify([managerFile('1'), managerFile('2')]), 'readme.txt': 'hi' })));
  assert.deepEqual(mixed.entries.map((e) => sourceLabel(e)), ['x.zip / 号.json · 第 1 项', 'x.zip / 号.json · 第 2 项']);
  assert.deepEqual(mixed.problems, []);
});

test('zip entries: only .json and .json.disabled are read, folders, __MACOSX, dot files and other types are left out, stored and deflated both work', async () => {
  setLocale('zh-CN');
  const body = JSON.stringify(managerFile('1'));
  const zip = makeZip([
    { name: 'workbuddy-1.json', data: body },
    { name: 'dir/', data: '', method: 0 },
    { name: '__MACOSX/._workbuddy-1.json', data: 'junk' },
    { name: '.hidden.json', data: body },
    { name: 'README.txt', data: 'hello' },
    { name: 'sub/workbuddy-2.json.disabled', data: body, method: 0 },
    { name: 'UPPER.JSON', data: body },
    { name: 'inner.zip', data: 'PK' },
    { name: '号.json', data: body },
  ]);
  const files = await readZipJsonFiles(zip);
  assert.deepEqual(files.map((f) => f.name), ['workbuddy-1.json', 'sub/workbuddy-2.json.disabled', 'UPPER.JSON', '号.json']);
  assert.ok(files.every((f) => f.data && !f.error));
  assert.equal(new TextDecoder().decode(files[1].data), body, 'a stored entry comes out as it went in');
  assert.equal(new TextDecoder().decode(files[0].data), body, 'and a deflated one');

  assert.equal((await planFromFile(asFile('only-text.zip', makeZip([{ name: 'a.txt', data: 'x' }])))).problems[0].reason, '压缩包里没有 .json 文件');
  assert.equal((await planFromFile(asFile('empty.zip', makeZip([])))).problems[0].reason, '压缩包里没有 .json 文件');
});

test('a damaged, hostile or unsupported zip is refused with a reason, and a bad entry does not hide the good ones', async () => {
  setLocale('zh-CN');
  const body = JSON.stringify(managerFile('1'));
  const reasonOf = async (bytes, name = 'z.zip') => (await planFromFile(asFile(name, bytes))).problems.map((p) => p.reason);

  // 不是 zip / 被截断 / 目录指向别处
  assert.deepEqual(await reasonOf(new TextEncoder().encode('this is not a zip file at all, just text')), ['不是有效的 zip 文件']);
  assert.deepEqual(await reasonOf(new Uint8Array(0)), ['不是有效的 zip 文件']);
  const good = makeZip([{ name: 'a.json', data: body }]);
  assert.deepEqual(await reasonOf(good.slice(0, good.length - 10)), ['不是有效的 zip 文件']);
  const wild = good.slice();
  new DataView(wild.buffer).setUint32(wild.length - 6, 0x7fffffff, true); // 目录偏移
  assert.deepEqual(await reasonOf(wild), ['不是有效的 zip 文件']);

  // ZIP64 / 太多条目 / 解压后太大
  const zip64 = good.slice();
  new DataView(zip64.buffer).setUint16(zip64.length - 12, 0xffff, true);
  assert.deepEqual(await reasonOf(zip64), ['不支持 ZIP64 的压缩包']);
  const many = good.slice();
  new DataView(many.buffer).setUint16(many.length - 12, IMPORT_ZIP_MAX_ENTRIES + 1, true);
  assert.deepEqual(await reasonOf(many), ['压缩包里的文件太多']);
  const huge = makeZip(Array.from({ length: 17 }, (_, n) => ({ name: `f${n}.json`, data: '', declaredSize: 2 * 1024 * 1024 })));
  assert.deepEqual(await reasonOf(huge), ['解压后的内容太大']);
  assert.equal((await planFromFile({ name: 'big.zip', size: IMPORT_ZIP_MAX_BYTES + 1, arrayBuffer: async () => { throw new Error('must not be read'); } })).problems[0].reason, '压缩包不能超过 32 MB');

  // 单个条目的问题：加密、没见过的压缩方式、坏的 deflate 数据、炸弹（声称的大小是假的）、大小对不上
  const mixed = makeZip([
    { name: 'secret.json', data: body, flags: 0x801 },
    { name: 'odd.json', data: body, method: 12, rawBody: Buffer.from(body) },
    { name: 'corrupt.json', data: body, rawBody: Buffer.from('this is not deflate data'), declaredSize: body.length },
    { name: 'bomb.json', data: Buffer.alloc(3 * 1024 * 1024, 0x20) },
    { name: 'liar.json', data: Buffer.alloc(3 * 1024 * 1024, 0x20), declaredSize: 100 },
    { name: 'short.json', data: body, declaredSize: body.length + 5 },
    { name: 'good.json', data: body },
  ]);
  const plan = await planFromFile(asFile('mixed.zip', mixed));
  assert.deepEqual(plan.entries.map((e) => e.source), ['mixed.zip / good.json'], 'the good one is still read');
  assert.deepEqual(
    plan.problems.map((p) => [p.source, p.reason]),
    [
      ['mixed.zip / secret.json', '加密的条目不能读取'],
      ['mixed.zip / odd.json', '不支持的压缩方式'],
      ['mixed.zip / corrupt.json', '压缩包里的这个文件损坏了'],
      ['mixed.zip / bomb.json', '文件不能超过 2 MB'],
      ['mixed.zip / liar.json', '压缩包里的这个文件损坏了'],
      ['mixed.zip / short.json', '压缩包里的这个文件损坏了'],
    ],
  );
});

test('an entry is only inflated up to the size the archive declares for it, so a lying archive cannot make the page do gigabytes of work', { timeout: 60_000 }, async () => {
  setLocale('zh-CN');
  // 4000 个条目，都指向同一段「解压出来有 2 MiB」的数据，目录里却写着只有 1 个字节：
  // 每个条目只要解压到 2 个字节就停；要是每个都解压到 2 MiB 才发现对不上，这里要做 8 GB 的解压
  const bomb = deflateRawSync(Buffer.alloc(2 * 1024 * 1024, 0x20));
  const entries = Array.from({ length: 4000 }, (_, n) => ({ name: `bomb-${n}.json`, data: 'x', declaredSize: 1, rawBody: bomb }));
  const started = Date.now();
  const plan = await planFromFile(asFile('bombs.zip', makeZip(entries)));
  const elapsed = Date.now() - started;
  assert.equal(plan.entries.length, 0);
  assert.equal(plan.problems.length, 4000);
  assert.ok(plan.problems.every((p) => p.reason === '压缩包里的这个文件损坏了'));
  assert.ok(elapsed < 15_000, `took ${elapsed} ms`);

  // 声称的大小加起来也有上限（解压前就知道）：每个都声称 2 MiB，十七个就超过了 32 MiB
  const declared = makeZip(Array.from({ length: 40 }, (_, n) => ({ name: `d${n}.json`, data: '', declaredSize: 2 * 1024 * 1024 })));
  assert.equal((await planFromFile(asFile('declared.zip', declared))).problems[0].reason, '解压后的内容太大');
});

test('file names are cleaned for display: control, zero-width and direction-changing characters never reach the page', async () => {
  setLocale('zh-CN');
  for (const [raw, shown] of [
    ['a\nb\u0000c.json', 'a b c.json'],
    ['a‮b.json', 'a b.json'],
    ['a​b‏c.json', 'a b c.json'],
    ['a\u0085b c d.json', 'a b c d.json'],
    ['⁦x⁩.json', 'x .json'],
    ['﻿name.json', 'name.json'],
  ]) {
    assert.equal(fileLabel(raw), shown, JSON.stringify(raw));
    assert.equal((await planFromFile(asFile(raw, 'oops'))).problems[0].source, shown, 'the source shown in a result is the cleaned one too');
  }
  assert.equal(fileLabel(''), '未命名文件');
  assert.equal(fileLabel(' ​ '), '未命名文件');
  assert.ok(fileLabel(`${'n'.repeat(300)}.json`).length <= 120);
  assert.equal(fileLabel('账号 1.json'), '账号 1.json', 'ordinary names, Chinese ones too, are kept');
});

test('the device token is dropped wherever the Manager could have put it, and nothing else about the account is touched', () => {
  setLocale('zh-CN');
  const text = JSON.stringify([
    { uid: '1', accessToken: 'AT-1', device_token: 'DEVICE-A', deviceToken: 'DEVICE-B' },
    { account: { uid: '2', device_token: 'DEVICE-C' }, auth: { accessToken: 'AT-2', deviceToken: 'DEVICE-D', refreshToken: 'RT-2' } },
    { uid: '3', accessToken: 'AT-3', proxy: 'route-a', weight: 2, credits: 5 },
  ]);
  const plan = planFromText('m.json', text);
  const sent = batchText(plan.entries);
  assert.ok(!sent.includes('DEVICE'), sent);
  assert.deepEqual(plan.entries[1].value, { account: { uid: '2' }, auth: { accessToken: 'AT-2', refreshToken: 'RT-2' } });
  assert.deepEqual(plan.entries[2].value, { uid: '3', accessToken: 'AT-3', proxy: 'route-a', weight: 2, credits: 5 }, 'the other keys are for the plugin to ignore');
  // 原来的对象没被改动（读出来的内容不能反过来改掉输入）
  const original = { uid: '1', accessToken: 'A', device_token: 'D' };
  planFromText('x', JSON.stringify(original));
  assert.equal(original.device_token, 'D');
});

test('an object that is an accounts wrapper and an account at the same time is refused as a whole, by the pre-check and by the reader alike', () => {
  setLocale('zh-CN');
  const inner = managerFile('1');
  const reason = '里面既有 accounts 列表，又有账号自己的字段，分不清是哪一个，请拆开';
  for (const key of ['accessToken', 'access_token', 'refreshToken', 'refresh_token', 'auth', 'account', 'uid', 'uin', 'userId', 'user_id']) {
    const ambiguous = { [key]: key === 'auth' || key === 'account' ? {} : 'x', accounts: [inner] };
    assert.equal(hasAmbiguousWrapper(ambiguous), true, key);
    assert.equal(precheckImport(JSON.stringify(ambiguous)).error, reason, key);
    const plan = planFromText('w.json', JSON.stringify(ambiguous));
    assert.deepEqual(plan.entries, [], key);
    assert.deepEqual(plan.problems.map((p) => p.reason), [reason], key);
  }
  // 外壳上别的字段不碍事；accounts 不是数组就不是外壳；数组和普通账号不受影响
  for (const fine of [{ version: 1, accounts: [inner] }, { accounts: 'x', uid: '1', accessToken: 'a' }, [inner], inner, null, 'x', 7]) {
    assert.equal(hasAmbiguousWrapper(fine), false, JSON.stringify(fine));
  }
  assert.equal(precheckImport(JSON.stringify({ version: 1, accounts: [inner] })).ok, true);
  assert.equal(planFromText('w.json', JSON.stringify({ version: 1, accounts: [inner] })).entries.length, 1);
});

test('pasted text has a size limit of its own, so a huge paste cannot make the page spend its time parsing', () => {
  setLocale('zh-CN');
  assert.equal(PASTE_MAX_CHARS, 2 * 1024 * 1024);
  const big = `[${'{"uid":"1","accessToken":"a"},'.repeat(Math.ceil(PASTE_MAX_CHARS / 29))}{}]`;
  assert.ok(big.length > PASTE_MAX_CHARS);
  const check = precheckImport(big);
  assert.equal(check.ok, false);
  assert.equal(check.error, '粘贴的内容太大，最多 2 MB，请改用上传文件');
  assert.equal(precheckImport(`{"uid":"1","accessToken":"${'a'.repeat(1000)}"}`).ok, true, 'ordinary pastes are untouched');
});

test('whatever bytes a zip is made of, reading it never throws and never reads more than the limits allow', async () => {
  setLocale('zh-CN');
  const body = JSON.stringify(managerFile('1'));
  const base = makeZip([{ name: 'a.json', data: body }, { name: 'b.json', data: body, method: 0 }, { name: 'c.txt', data: 'x' }]);
  let seed = 123456789;
  const next = () => {
    seed = (Math.imul(seed, 1103515245) + 12345) & 0x7fffffff;
    return seed;
  };
  for (let round = 0; round < 400; round += 1) {
    const bytes = base.slice();
    const flips = 1 + (next() % 6);
    for (let i = 0; i < flips; i += 1) bytes[next() % bytes.length] = next() & 0xff;
    const cut = next() % 4 === 0 ? bytes.slice(0, next() % bytes.length) : bytes;
    const plan = await planFromFile(asFile('fuzz.zip', cut));
    assert.ok(Array.isArray(plan.entries) && Array.isArray(plan.problems), `round ${round}`);
    for (const problem of plan.problems) assert.ok(problem.reason, `round ${round}`);
  }
});

test('the same uid is kept once across files, the limit on accounts is applied, and the uid is read where the plugin reads it', () => {
  setLocale('zh-CN');
  assert.equal(entryUid({ account: { uid: 'A' }, uid: 'B', auth: { uid: 'Z' } }), 'A', 'account first, like the plugin');
  assert.equal(entryUid({ uid: ' B ' }), 'B');
  assert.equal(entryUid({ auth: { user_id: 'C' } }), 'C');
  assert.equal(entryUid({ uin: 'D' }), 'D');
  assert.equal(entryUid({ account: { userId: 'E' } }), 'E');
  for (const odd of [{ uid: 5 }, { uid: '' }, { uid: '   ' }, {}, { account: 'x' }, { account: null, auth: [] }]) assert.equal(entryUid(odd), '', JSON.stringify(odd));

  const a = planFromText('a.json', JSON.stringify([managerFile('1'), managerFile('2')]));
  const b = planFromText('b.json', JSON.stringify([managerFile('2'), { accessToken: 'no uid' }, { accessToken: 'also no uid' }, managerFile('1')]));
  const merged = dedupeEntries(mergePlans([a, b]));
  assert.deepEqual(merged.entries.map((e) => `${e.source}#${e.position}`), ['a.json#0', 'a.json#1', 'b.json#1', 'b.json#2'], 'entries without a uid are left for the plugin to judge');
  assert.deepEqual(merged.problems.map((p) => [sourceLabel(p), p.reason]), [
    ['b.json · 第 1 项', '和前面的账号是同一个（uid 相同）'],
    ['b.json · 第 4 项', '和前面的账号是同一个（uid 相同）'],
  ]);
  assert.deepEqual(dedupeEntries(emptyPlan()), emptyPlan());
});

test('a round sends at most the limit and what is left over, or was not sent after a failure, stays for the next round', () => {
  const entries = Array.from({ length: IMPORT_MAX_ACCOUNTS + 5 }, (_, i) => ({ source: 's', position: i, count: 2000, value: { uid: String(i) } }));
  const split = splitForRun(entries);
  assert.equal(split.now.length, IMPORT_MAX_ACCOUNTS);
  assert.deepEqual(split.later, entries.slice(IMPORT_MAX_ACCOUNTS), 'the rest is kept, not dropped');
  assert.deepEqual(splitForRun(entries.slice(0, 3)), { now: entries.slice(0, 3), later: [] });
  assert.deepEqual(splitForRun([]), { now: [], later: [] });

  // 一轮之后留下的：留到下一轮的 + 没发出去的；回答了的（导入了的、被插件跳过的）和太大没发的不留
  const six = entriesOf(6, 10);
  const batchPlan = { batches: [six.slice(0, 2), six.slice(2, 4), six.slice(4, 5)], oversize: [], dropped: [six[5]] };
  const later = [{ ...six[0], position: 99 }];
  const run = { imported: [], skipped: [], failure: '', notSent: 0, answered: [...six.slice(0, 2)] };
  assert.deepEqual(
    unsentAfter({ now: six, later }, batchPlan, run),
    [...six.slice(2, 5), ...later],
    'the answered two and the too-large one are gone, the rest and the later ones stay, in order',
  );
  assert.deepEqual(unsentAfter({ now: six, later: [] }, batchPlan, { ...run, answered: six.slice(0, 5) }), [], 'everything answered: nothing stays');
});

test('a batch is measured on the bytes of what the host receives, so Chinese text and escapes cannot push one over the limit', () => {
  // 审查里复现的那种批：文本的字节数没超、整个入参的字符数也没超，但整个入参的字节数超了
  // （中文一个字符三个字节，引号在入参里再转义一层）。宿主两样都量，所以这样的一批会被宿主拒绝
  const heavy = (n) => ({
    source: 'p',
    position: n,
    count: 2,
    value: { uid: `u${n}`, accessToken: 'a'.repeat(300), refreshToken: 'r'.repeat(300), note: '中'.repeat(2250), ...Object.fromEntries(Array.from({ length: 1750 }, (_, k) => [`k${k}`, 'v'])) },
  });
  const bytes = (text) => new TextEncoder().encode(text).length;
  const entries = [heavy(0), heavy(1)];
  const pairText = batchText(entries);
  const pairWire = JSON.stringify({ text: pairText, site: 'cn' });
  // 先证明这一对确实是那种批：旧的两项检查（入参字符数、文本字节数）都会放行，整个入参的字节数却超了
  assert.ok(pairWire.length <= IMPORT_BATCH_LIMIT && bytes(pairText) <= IMPORT_BATCH_LIMIT, 'the old two checks let the pair through');
  assert.ok(bytes(pairWire) > IMPORT_BATCH_LIMIT, `but its bytes on the wire are ${bytes(pairWire)}`);

  const { batches, oversize } = planBatches(entries, 'cn');
  assert.deepEqual(oversize, []);
  assert.deepEqual(batches.map((batch) => batch.length), [1, 1], 'so the pair is split');
  for (const batch of batches) {
    const wire = JSON.stringify({ text: batchText(batch), site: 'cn' });
    assert.ok(bytes(wire) <= IMPORT_BATCH_LIMIT && bytes(wire) <= 65536, `bytes on the wire: ${bytes(wire)}`);
  }
  // 单个就放不下的（整个入参的字节数超了）：不发，记成问题
  const lone = { ...heavy(2), value: { ...heavy(2).value, extra: '中'.repeat(12_000) } };
  const alone = planBatches([lone], 'cn');
  assert.deepEqual(alone.batches, []);
  assert.deepEqual(alone.oversize.map((p) => p.reason), ['这一项太大，没有发送']);
  assert.deepEqual(alone.dropped, [lone], 'and it is reported as dealt with, so it is not kept for a retry');
});

/** n 个账号；每个账号带 size 个字符的令牌 */
function entriesOf(n, size = 1500, extra = {}) {
  return Array.from({ length: n }, (_, i) => ({
    source: 'p',
    position: i,
    count: n,
    value: { uid: `u${i}`, accessToken: `a${i}-${'x'.repeat(size)}`, refreshToken: `r${i}-${'y'.repeat(size)}`, ...extra },
  }));
}

const wireLength = (batch, site) => JSON.stringify(site ? { text: batchText(batch), site } : { text: batchText(batch) }).length;

test('accounts are packed into batches that fit what the host accepts, in order, with nothing lost', () => {
  assert.equal(IMPORT_BATCH_ACCOUNTS, 20);
  assert.ok(IMPORT_BATCH_LIMIT < RPC_JSON_LIMIT);

  // 个数的上限：小账号一批最多 20 个
  const small = planBatches(entriesOf(45, 10), 'cn');
  assert.deepEqual(small.batches.map((b) => b.length), [20, 20, 5]);
  assert.deepEqual(small.oversize, []);

  // 字节的上限：每个账号约 3 KB，一批放不满 20 个
  for (const site of [undefined, 'cn', 'workbuddy']) {
    const input = entriesOf(100);
    const { batches, oversize } = planBatches(input, site);
    assert.deepEqual(oversize, []);
    assert.ok(batches.length > 5, `${batches.length} batches`);
    for (const batch of batches) {
      assert.ok(batch.length >= 1 && batch.length <= IMPORT_BATCH_ACCOUNTS);
      assert.ok(wireLength(batch, site) <= RPC_JSON_LIMIT, `host sees ${wireLength(batch, site)} chars`);
      assert.ok(wireLength(batch, site) <= IMPORT_BATCH_LIMIT);
    }
    assert.deepEqual(batches.flat(), input, 'the order is kept and nothing is lost');
  }

  // 引号在序列化时会翻倍；中文一个字符占三个字节（插件按字节卡 64 KiB）
  for (const extra of [{ note: '"'.repeat(1500) }, { nickname: '号'.repeat(1500) }, { note: '\\'.repeat(1500) }]) {
    const { batches } = planBatches(entriesOf(60, 300, extra), 'cn');
    assert.deepEqual(batches.flat().length, 60);
    for (const batch of batches) {
      assert.ok(wireLength(batch, 'cn') <= RPC_JSON_LIMIT, 'characters on the wire');
      assert.ok(new TextEncoder().encode(batchText(batch)).length <= IMPORT_BATCH_LIMIT, 'bytes of the text');
    }
  }

  // 单个账号就放不进一批：不发，记成问题，前后的照常
  const mixed = entriesOf(3, 100);
  mixed[1].value.accessToken = 'z'.repeat(70_000);
  const split = planBatches(mixed, 'cn');
  assert.deepEqual(split.batches.flat().map((e) => e.position), [0, 2]);
  assert.deepEqual(split.oversize.map((p) => [p.position, p.reason]), [[1, '这一项太大，没有发送']]);
  assert.deepEqual(planBatches([], 'cn'), { batches: [], oversize: [], dropped: [] });
});

test('batches are sent one after another; what the plugin skips is pointed back at the file it came from', async () => {
  setLocale('zh-CN');
  const entries = ['a.json', 'b.json'].flatMap((source, file) =>
    Array.from({ length: 2 }, (_, position) => ({ source, position, count: 2, value: managerFile(`${file}${position}`) })),
  );
  const batches = [entries.slice(0, 3), entries.slice(3)];
  const sent = [];
  const replies = [
    { ok: true, imported: [{ accountId: 'wb-a0', nickname: 'x', site: 'cn' }, { accountId: 'wb-a1', nickname: 'y', site: 'cn', replaced: true }], skipped: [{ index: 1, reason: '已有更新的凭证，没有覆盖' }] },
    { ok: true, imported: [{ accountId: 'wb-b1', nickname: 'z', site: 'cn' }], skipped: [] },
  ];
  const progress = [];
  const run = await runImport(batches, async (text, site) => { sent.push({ text, site }); return replies[sent.length - 1]; }, 'cn', (done, total) => progress.push([done, total]));

  assert.deepEqual(sent.map((s) => s.site), ['cn', 'cn']);
  assert.deepEqual(sent.map((s) => JSON.parse(s.text).length), [3, 1]);
  assert.deepEqual(JSON.parse(sent[0].text)[1], entries[1].value, 'what is sent is the account object itself');
  assert.deepEqual(run.answered, entries, 'every account of a batch the plugin answered is answered, skipped ones too');
  assert.deepEqual(run.imported.map((i) => i.accountId), ['wb-a0', 'wb-a1', 'wb-b1']);
  assert.equal(run.imported[1].replaced, true);
  assert.deepEqual(run.skipped, [{ label: 'a.json · 第 2 项', reason: '已有更新的凭证，没有覆盖' }], 'index 1 of the first batch is the 2nd account of a.json');
  assert.equal(run.failure, '');
  assert.equal(run.notSent, 0);
  assert.deepEqual(progress, [[0, 4], [3, 4], [4, 4]]);
  assert.equal(importRunSummary(run.imported.length, run.skipped.length), '已导入 3 个，跳过 1 个');
  assert.equal(importRunSummary(2, 0), '已导入 2 个');

  // 插件报告的位置对不上任何账号：只说「其中一项」，不猜
  const odd = await runImport([entries.slice(0, 1)], async () => ({ ok: true, imported: [], skipped: [{ index: 7, reason: 'r' }, { index: -1, reason: 'q' }] }), undefined);
  assert.deepEqual(odd.skipped.map((s) => s.label), ['其中一项', '其中一项']);
  // 没有批：什么都不发
  let calls = 0;
  const none = await runImport([], async () => { calls += 1; return { ok: true, imported: [], skipped: [] }; }, undefined);
  assert.deepEqual([none.imported, none.skipped, none.failure, none.notSent, calls], [[], [], '', 0, 0]);
});

test('when a batch fails as a whole the import stops, what was imported stays, and the unsent count is reported', async () => {
  setLocale('zh-CN');
  const entries = entriesOf(7, 10);
  const batches = [entries.slice(0, 3), entries.slice(3, 5), entries.slice(5)];
  let calls = 0;
  const run = await runImport(batches, async () => {
    calls += 1;
    if (calls === 1) return { ok: true, imported: [{ accountId: 'wb-1', nickname: '', site: 'cn' }], skipped: [] };
    return { ok: false, code: 'host', message: '宿主暂时不可用' };
  }, undefined);
  assert.equal(calls, 2, 'the third batch is not sent after the second failed');
  assert.equal(run.imported.length, 1);
  assert.match(run.failure, /宿主暂时不可用/);
  assert.equal(run.notSent, 4, 'the failed batch and the one after it');
  assert.deepEqual(run.answered, entries.slice(0, 3), 'only the first batch was answered');
  assert.deepEqual(
    unsentAfter({ now: entries, later: [] }, { batches, oversize: [], dropped: [] }, run),
    entries.slice(3),
    'a retry sends only what was not answered',
  );

  // 请求没发出去（网络、被中断）：说明里不带异常的任何细节
  const thrown = await runImport(batches, async () => { throw new Error('socket hang up AT-SECRET'); }, undefined);
  assert.equal(thrown.failure, '没能联系上插件，剩下的没有发送');
  assert.equal(thrown.notSent, 7);
  assert.ok(!JSON.stringify(thrown).includes('SECRET'));
});

test('every text the import sources can produce has an English translation', async () => {
  setLocale('en-US');
  try {
    const body = JSON.stringify(managerFile('1'));
    const texts = [];
    const collect = (plan) => texts.push(...plan.problems.map((p) => `${sourceLabel(p)}|${p.reason}`));
    for (const raw of ['', '{bad', '[]', '[1]']) collect(planFromText('x.json', raw));
    for (const name of ['x.pdf', '']) collect(await planFromFile(asFile(name, 'x')));
    collect(await planFromFile(asFile('big.json', 'x', IMPORT_FILE_MAX_BYTES + 1)));
    collect(await planFromFile({ name: 'e.json', size: 1, arrayBuffer: async () => { throw new Error('x'); } }));
    collect(await planFromFile(asFile('big.zip', 'x', IMPORT_ZIP_MAX_BYTES + 1)));
    collect(await planFromFile(asFile('empty.zip', makeZip([]))));
    collect(await planFromFile(asFile('bad.zip', new Uint8Array(40))));
    const good = makeZip([{ name: 'a.json', data: body }]);
    const zip64 = good.slice();
    new DataView(zip64.buffer).setUint16(zip64.length - 12, 0xffff, true);
    collect(await planFromFile(asFile('zip64.zip', zip64)));
    const many = good.slice();
    new DataView(many.buffer).setUint16(many.length - 12, IMPORT_ZIP_MAX_ENTRIES + 1, true);
    collect(await planFromFile(asFile('many.zip', many)));
    collect(await planFromFile(asFile('huge.zip', makeZip(Array.from({ length: 17 }, (_, n) => ({ name: `f${n}.json`, data: '', declaredSize: 2 * 1024 * 1024 }))))));
    collect(await planFromFile(asFile('entries.zip', makeZip([
      { name: 'secret.json', data: body, flags: 0x801 },
      { name: 'odd.json', data: body, method: 12, rawBody: Buffer.from(body) },
      { name: 'corrupt.json', data: body, rawBody: Buffer.from('nope'), declaredSize: body.length },
      { name: 'bomb.json', data: Buffer.alloc(3 * 1024 * 1024, 0x20) },
    ]))));
    collect(dedupeEntries(mergePlans([planFromText('a.json', body), planFromText('b.json', body)])));
    collect(planFromText('w.json', JSON.stringify({ accounts: [managerFile('1')], accessToken: 'x' })));
    collect(await planFromFile(asFile('bomb.zip', makeZip([{ name: 'liar.json', data: Buffer.alloc(100_000, 0x20), declaredSize: 10 }]))));
    texts.push(fileLabel(''));
    collect({ entries: [], problems: planBatches([{ ...entriesOf(1)[0], value: { big: 'z'.repeat(70_000) } }], 'cn').oversize });
    const run = await runImport([entriesOf(2, 1)], async () => ({ ok: true, imported: [], skipped: [{ index: 5, reason: 'r' }] }), undefined);
    texts.push(...run.skipped.map((s) => s.label));
    texts.push((await runImport([entriesOf(2, 1)], async () => { throw new Error('x'); }, undefined)).failure);
    texts.push(importRunSummary(1, 0), importRunSummary(1, 2));
    assert.ok(texts.length >= 20, `${texts.length} texts`);
    for (const text of texts) assert.ok(!HAN.test(text), `no English translation for: ${text}`);
  } finally {
    setLocale('zh-CN');
  }
});

test('a text from the plugin never carries a token into the page', () => {
  const jwt = 'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4ifQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c';
  const hex = '0123456789abcdef0123456789abcdef';
  const opaque = 'Zx9KpL3mQw7RtY2uVb8NcA5dEf1GhJ4kSo6';
  const dirty = [
    `Authorization: Bearer ${jwt} 被拒绝`,
    `请求头 bearer abcdef1234567890 无效`,
    `access_token=${opaque}&x=1`,
    `{"refresh_token": "${opaque}"}`,
    `refresh-token: ${hex}`,
    `占位密钥 ${hex} 已写入`,
    `key sk-${'a1B2c3D4'.repeat(3)} leaked`,
    `ghp_${'A1b2C3d4'.repeat(4)}`,
    `码 ${opaque}${opaque} 过期`,
    `password=hunter2hunter2`,
    `静态 Key ck_live_SECRET_KEY_9 已导入`,
    `pt_abcdef1234567890 不能用`,
  ];
  for (const text of dirty) {
    const clean = redactSecrets(text);
    for (const secret of [jwt, hex, opaque, 'abcdef1234567890', 'hunter2hunter2', 'a1B2c3D4a1B2c3D4', 'ck_live_SECRET_KEY_9', 'pt_abcdef1234567890']) {
      assert.ok(!clean.includes(secret), `${text} -> ${clean}`);
    }
    assert.ok(clean.includes('***'), clean);
    assert.ok(!safeText(text).includes(opaque.slice(0, 20)), text);
  }
  // 抹掉的是令牌，不是整句话
  assert.equal(redactSecrets(`Bearer ${jwt}`), 'Bearer ***');
  assert.equal(redactSecrets(`access_token=${opaque}&x=1`), 'access_token=***&x=1');
  assert.equal(redactSecrets(`占位密钥 ${hex} 已写入`), '占位密钥 *** 已写入');

  // 普通内容原样保留
  for (const fine of [
    '同步完成：新增 3 个模型，上游已下线 1 个',
    '账号「小明」令牌已刷新，2 小时后到期',
    '模型 workbuddy-claude-sonnet-4-5-20250929-thinking 已登记',
    'workbuddy-glm-5.2',
    '账号 3f2b8c1e-7d44-4b0a-9a51-0c6e2f7d9a10 未登记到宿主',
    'GET https://www.codebuddy.cn/v2/plugin/accounts 返回 502',
    'token 已过期，请重新登录',
    'tokens refreshed: 3',
    'PluginUpstreamRegistry 不可用',
    'HTTP 429, Retry-After: 30',
    'ck_ab pt_x script_partition lock_free',
    '',
  ]) {
    assert.equal(redactSecrets(fine), fine, fine);
  }

  assert.equal(safeText(undefined), '');
  assert.equal(safeText(42), '');
  assert.equal(safeText(null), '');
  assert.equal(safeText('  a\u0000b\u0007c\td\n  '), 'abc\td', 'control characters go, tabs and line breaks stay');
  assert.equal(safeText('x'.repeat(400)).length, 300, 'long texts are cut');
  assert.ok(safeText('x'.repeat(400)).endsWith('…'));
  assert.equal(safeText('y'.repeat(50), 10), 'yyyyyyyyy…');
  setLocale('zh-CN');
  assert.equal(failureText({ message: '' }), '操作失败');
  assert.equal(failureText({ message: `denied Bearer ${jwt}` }), 'denied Bearer ***');
});

test('only an http(s) address without credentials is ever a link', () => {
  assert.equal(authLink('https://www.codebuddy.cn/login?state=abc123&platform=ide'), 'https://www.codebuddy.cn/login?state=abc123&platform=ide');
  assert.equal(authLink('  http://localhost:3000/cb  '), 'http://localhost:3000/cb');
  for (const unsafe of [
    'javascript:alert(1)',
    'JaVaScRiPt:alert(1)',
    'data:text/html,<script>alert(1)</script>',
    'vbscript:msgbox(1)',
    'file:///etc/passwd',
    '//evil.example/x',
    '/relative/path',
    'https://user:secret@evil.example/',
    'https://evil.example/"onmouseover="alert(1)',
    'https://evil.example/a b',
    'https://evil.example/<script>',
    'https://',
    '',
    '   ',
    null,
    undefined,
    42,
    {},
  ]) {
    assert.equal(authLink(unsafe), null, String(unsafe));
  }
});

test('the plugin state is completed and cleaned so the page never checks for missing parts', () => {
  setLocale('zh-CN');
  const empty = normalizeState(null);
  assert.deepEqual(empty.accounts, []);
  assert.deepEqual(empty.logins, []);
  assert.deepEqual(empty.activity, []);
  assert.deepEqual(empty.settings, DEFAULT_SETTINGS);
  assert.deepEqual(empty.vendor, { name: 'WorkBuddy', modelPrefix: 'workbuddy-' });
  assert.equal(empty.plugin.hostSupport, true, 'a plugin that does not say otherwise is not shown as unsupported');
  assert.equal(empty.plugin.registered, false, 'but it has to say it is registered');
  assert.equal(empty.models.count, 0);
  assert.equal(empty.models.hostCatalogRoom, -1, 'unknown room is not zero');
  assert.deepEqual(normalizeState('not an object'), empty);
  assert.deepEqual(normalizeState([1, 2]), empty);

  const state = normalizeState({
    plugin: { version: '1.0.0', sdkVersion: '1', hostSupport: true, registered: true, note: '在线' },
    vendor: { name: 'WorkBuddy', modelPrefix: 'workbuddy-' },
    settings: { autoSync: false, syncIntervalMinutes: 720, refreshAheadMinutes: 30, loginProxyChannelId: '', allowDataUse: true },
    accounts: [
      wireAccount(),
      wireAccount({ accountId: 'wb-2', uid: '2', nickname: '', status: 'reauth', expiresAt: NOW - HOUR, lastUsedAt: Math.floor(NOW / 1000), credits: null }),
      wireAccount({ accountId: '', nickname: '没有 id' }),
      null,
      'junk',
      wireAccount({ accountId: 'wb-3', status: 'nonsense', site: 'mars', realm: undefined, models: -4, hostRegistered: false, enterprise: true }),
    ],
    logins: [
      { loginId: 'l1', site: 'intl', status: 'pending', authUrl: ' https://auth.example/x ', startedAt: at(0), expiresAt: at(10 * MINUTE), message: '' },
      { loginId: 'l2', site: 'cn', status: 'done', authUrl: 'https://auth.example/old', accountId: 'wb-1001' },
      { loginId: 'l3', site: 'cn', status: 'exploded', message: '出错了' },
      { loginId: '', status: 'pending' },
      7,
    ],
    models: {
      count: 40,
      enabled: 33,
      unpriced: ['glm-5.2', 'glm-5.2', ' kimi-k2 ', '', 7, null],
      offline: ['old-model'],
      lastSyncAt: NOW,
      lastSyncOk: true,
      lastSyncNote: '新增 2 个',
      hostCatalogRoom: 460,
    },
    activity: [
      { at: at(-MINUTE), level: 'warn', text: '刷新令牌失败，稍后重试' },
      { at: at(-2 * MINUTE), level: 'weird', text: '同步完成' },
      { at: at(-3 * MINUTE), level: 'error' },
      { at: at(-4 * MINUTE), level: 'error', text: '   ' },
    ],
  });
  assert.equal(state.plugin.note, '在线');
  assert.deepEqual(state.settings, { autoSync: false, syncIntervalMinutes: 720, refreshAheadMinutes: 30, loginProxyChannelId: '', allowDataUse: true });

  assert.deepEqual(state.accounts.map((a) => a.accountId), ['wb-1001', 'wb-2', 'wb-3'], 'accounts without an id are dropped');
  const [first, second, third] = state.accounts;
  assert.equal(first.expiresAt, at(3 * DAY), 'ISO strings are normalized');
  assert.deepEqual(first.credits, { remaining: 1250, total: 5000, checkedAt: at(-10 * MINUTE) });
  assert.equal(second.expiresAt, at(-HOUR), 'milliseconds become ISO');
  assert.equal(second.lastUsedAt, new Date(Math.floor(NOW / 1000) * 1000).toISOString(), 'seconds become ISO');
  assert.equal(second.credits, null);
  assert.equal(second.nickname, '');
  assert.equal(third.status, 'error', 'a status the page does not know is not shown as fine');
  assert.equal(third.site, 'cn', 'an unknown site falls back to the default');
  assert.equal(third.realm, 'cn');
  assert.equal(third.models, 0);
  assert.equal(third.hostRegistered, false);
  assert.equal(third.enterprise, true);
  assert.equal(normalizeAccount(wireAccount({ site: 'intl', realm: undefined })).realm, 'global');
  assert.equal(normalizeAccount(wireAccount({ site: 'intl', realm: 'cn' })).realm, 'cn', 'a stated realm wins');

  assert.deepEqual(state.logins.map((l) => [l.loginId, l.status, l.authUrl]), [
    ['l1', 'pending', 'https://auth.example/x'],
    ['l2', 'done', ''],
    ['l3', 'failed', ''],
  ]);
  assert.equal(state.logins[1].accountId, 'wb-1001');
  assert.equal(state.logins[0].accountId, undefined);
  assert.equal(normalizeLogin({ status: 'pending' }), null);
  assert.deepEqual(pendingLogins(state.logins).map((l) => l.loginId), ['l1']);

  assert.deepEqual(state.models.unpriced, ['glm-5.2', 'kimi-k2'], 'ids are trimmed, deduplicated and strings only');
  assert.deepEqual(state.models.offline, ['old-model']);
  assert.equal(state.models.lastSyncAt, at(0));
  assert.equal(state.models.lastSyncOk, true);
  assert.equal(state.models.hostCatalogRoom, 460);
  assert.equal(normalizeState({ models: { hostCatalogRoom: 0 } }).models.hostCatalogRoom, 0);

  assert.deepEqual(state.activity.map((a) => [a.level, a.text]), [
    ['warn', '刷新令牌失败，稍后重试'],
    ['info', '同步完成'],
  ]);

  // 数量有上限：插件出错也不会让页面生出几万个节点
  const big = normalizeState({
    accounts: Array.from({ length: 1500 }, (_, i) => wireAccount({ accountId: `wb-${i}` })),
    logins: Array.from({ length: 50 }, (_, i) => ({ loginId: `l${i}`, status: 'pending' })),
    activity: Array.from({ length: 300 }, (_, i) => ({ at: at(-i), text: `事件 ${i}` })),
    models: { unpriced: Array.from({ length: 900 }, (_, i) => `m${i}`) },
  });
  assert.equal(big.accounts.length, 1000);
  assert.equal(big.logins.length, 20);
  assert.equal(big.activity.length, 100);
  assert.equal(big.models.unpriced.length, 200);
});

test('a hostile or careless response leaves no token in anything the page shows', () => {
  const opaque = 'Zx9KpL3mQw7RtY2uVb8NcA5dEf1GhJ4kSo6';
  const jwt = 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVPmB92K27uhbUJU1p1r_wW1gFWFOEjXk';
  const state = normalizeState({
    plugin: { note: `注册失败 access_token=${opaque}` },
    accounts: [wireAccount({ statusNote: `refresh_token: ${opaque}` })],
    logins: [{ loginId: 'l1', status: 'failed', message: `Bearer ${jwt} 无效` }],
    models: { lastSyncNote: `上游返回 ${opaque}${opaque}` },
    activity: [{ at: at(0), text: `密钥 ${'ab'.repeat(16)} 已刷新` }],
  });
  const everything = JSON.stringify(state);
  for (const secret of [opaque, jwt, 'ab'.repeat(16)]) assert.ok(!everything.includes(secret), secret);
  assert.equal(normalizeSyncResult({ added: 1, note: `token=${opaque}` }).note, 'token=***');
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: `Bearer ${jwt}` }] }).skipped[0].reason, 'Bearer ***');
});

test('the accounts list is built from the plugin accounts with everything already worked out', () => {
  setLocale('zh-CN');
  const accounts = [
    normalizeAccount(wireAccount()),
    normalizeAccount(wireAccount({ accountId: 'wb-2', uid: '2', nickname: '', status: 'reauth', statusNote: '刷新令牌已失效', site: 'intl', realm: 'global', expiresAt: at(-HOUR), lastUsedAt: '', credits: null, models: 0, enterprise: true })),
    normalizeAccount(wireAccount({ accountId: 'wb-3', nickname: '丙', status: 'unregistered', hostRegistered: false, credits: { remaining: 0, total: 100, checkedAt: at(-DAY) }, site: 'workbuddy' })),
  ];
  const rows = accountRows(accounts, NOW);
  assert.deepEqual(rows.map((r) => r.key), ['wb-1001', 'wb-2', 'wb-3'], 'the plugin order is kept');

  const [ok, reauth, unregistered] = rows;
  assert.equal(ok.title, '小明');
  assert.equal(ok.siteText, '国内站');
  assert.deepEqual(ok.tag, { type: 'success', label: '正常' });
  assert.equal(ok.attention, false);
  assert.equal(ok.expiry.text, '3 天后');
  assert.equal(ok.credits.text, '1,250 / 5,000');
  assert.equal(ok.models, 12);
  assert.equal(ok.lastUsedText, '5 分钟前');
  assert.deepEqual(ok.actions, { refresh: true, check: true, register: false, relogin: false });

  assert.equal(reauth.title, 'wb-2', 'a nickname-less account is shown by its id');
  assert.equal(reauth.siteText, '官方国际站');
  assert.equal(reauth.enterprise, true);
  assert.equal(reauth.attention, true);
  assert.equal(reauth.note, '刷新令牌已失效');
  assert.equal(reauth.expiry.text, '已过期');
  assert.equal(reauth.expiry.expired, true);
  assert.equal(reauth.credits, null);
  assert.equal(reauth.lastUsedText, '—');
  assert.equal(reauth.lastUsedAbsolute, '');
  assert.equal(reauth.actions.relogin, true);
  assert.equal(reauth.actions.refresh, false);

  assert.equal(unregistered.siteText, '旧桌面端国际版');
  assert.deepEqual(unregistered.tag, { type: 'warning', label: '未登记' });
  assert.equal(unregistered.actions.register, true);
  assert.equal(unregistered.credits.tone, 'empty');
  assert.match(unregistered.note, /重新登记/);

  assert.deepEqual(accountRows([], NOW), []);

  // 刚用过、刚核对、刚同步的：服务器时钟快几秒也是「刚刚」，不是「1 分钟内」
  const [fresh] = accountRows([normalizeAccount(wireAccount({ lastUsedAt: at(8000), credits: { remaining: 5, total: 10, checkedAt: at(8000) } }))], NOW);
  assert.equal(fresh.lastUsedText, '刚刚');
  assert.equal(fresh.credits.checkedText, '刚刚');
  assert.equal(lastSyncView({ ...normalizeState(null).models, lastSyncAt: at(8000), lastSyncOk: true }, NOW).timeText, '刚刚');
  assert.equal(activityRows([{ at: at(8000), level: 'info', text: 'x' }], NOW)[0].time, '刚刚');
  // 令牌到期是将来的事，照旧
  assert.equal(accountRows([normalizeAccount(wireAccount({ expiresAt: at(8000) }))], NOW)[0].expiry.text, '1 分钟内');
});

test('the overview numbers, last sync, catalog room and lists', () => {
  setLocale('zh-CN');
  const state = normalizeState({
    accounts: [wireAccount(), wireAccount({ accountId: 'b', status: 'reauth' }), wireAccount({ accountId: 'c', status: 'unregistered' }), wireAccount({ accountId: 'd', status: 'expiring' })],
    models: { count: 40, enabled: 33, unpriced: ['a', 'b', 'c'], offline: ['x'], lastSyncAt: at(-3 * MINUTE), lastSyncOk: false, lastSyncNote: '上游 502', hostCatalogRoom: 0 },
  });
  assert.deepEqual(overviewStats(state), { accounts: 4, attention: 2, models: 40, enabled: 33, unpriced: 3, offline: 1 });
  assert.equal(catalogFull(state.models), true);
  assert.equal(catalogFull({ hostCatalogRoom: 1 }), false);
  assert.equal(catalogFull({ hostCatalogRoom: -1 }), false, 'unknown room is not full');

  const failed = lastSyncView(state.models, NOW);
  assert.equal(failed.tone, 'failed');
  assert.equal(failed.label, '同步失败');
  assert.equal(failed.timeText, '3 分钟前');
  assert.equal(failed.note, '上游 502');
  const ok = lastSyncView({ ...state.models, lastSyncOk: true }, NOW);
  assert.equal(ok.tone, 'ok');
  assert.equal(ok.label, '同步成功');
  const never = lastSyncView(normalizeState(null).models, NOW);
  assert.equal(never.tone, 'none');
  assert.equal(never.label, '尚未同步');
  assert.equal(never.timeText, '');

  assert.equal(syncSummary({ added: 2, existing: 38, offline: 1, note: '' }), '新增 2 个，已有 38 个，上游已下线 1 个');
  assert.deepEqual(normalizeSyncResult({ added: 2, existing: '5', offline: -1, note: 9 }), { added: 2, existing: 0, offline: 0, note: '' });

  assert.equal(hostModelId('workbuddy-', 'GLM-5.2'), 'workbuddy-glm-5.2');
  assert.equal(hostModelId('', 'Kimi-K2'), 'workbuddy-kimi-k2');

  const items = Array.from({ length: 20 }, (_, i) => i);
  assert.deepEqual(visibleItems(items, false, 12), { shown: items.slice(0, 12), hidden: 8 });
  assert.deepEqual(visibleItems(items, true, 12), { shown: items, hidden: 0 });
  assert.deepEqual(visibleItems(items.slice(0, 12), false, 12), { shown: items.slice(0, 12), hidden: 0 });
  assert.deepEqual(visibleItems([], false, 12), { shown: [], hidden: 0 });
  const copy = visibleItems(items, true, 12).shown;
  copy.pop();
  assert.equal(items.length, 20, 'the source list is never changed');

  const rows = activityRows(
    [
      { at: at(-2 * MINUTE), level: 'error', text: '刷新失败' },
      { at: at(-3 * HOUR), level: 'info', text: '登录完成' },
      { at: '', level: 'warn', text: '没有时间' },
    ],
    NOW,
  );
  assert.deepEqual(rows.map((r) => [r.time, r.level, r.levelLabel, r.text]), [
    ['2 分钟前', 'error', '错误', '刷新失败'],
    ['3 小时前', 'info', '信息', '登录完成'],
    ['—', 'warn', '警告', '没有时间'],
  ]);
  assert.equal(rows[2].absolute, '');
  assert.equal(new Set(rows.map((r) => r.key)).size, 3, 'rows have distinct keys');
  assert.equal(levelLabel('whatever'), '信息');
});

test('the result of an import is completed, its reasons are cleaned and it reads as a sentence', () => {
  setLocale('zh-CN');
  const result = normalizeImportResult({
    imported: [{ accountId: 'wb-1', nickname: '甲', site: 'intl' }, { accountId: 'wb-2', site: 'mars' }, null, 5],
    skipped: [{ index: 2, reason: '缺少 refreshToken' }, { index: 'x' }, 'junk'],
  });
  assert.deepEqual(result.imported, [
    { accountId: 'wb-1', nickname: '甲', site: 'intl', replaced: false },
    { accountId: 'wb-2', nickname: '', site: 'cn', replaced: false },
  ]);
  assert.deepEqual(result.skipped, [
    { index: 2, reason: '缺少 refreshToken' },
    { index: -1, reason: '未说明原因' },
  ]);
  assert.deepEqual(normalizeImportResult(null), { imported: [], skipped: [] });
  assert.equal(importSummary(result), '已导入 2 个，跳过 2 个');
  assert.equal(importSummary({ imported: [{}, {}, {}], skipped: [] }), '已导入 3 个');
  assert.equal(importSummary({ imported: [], skipped: [{ index: 0, reason: 'x' }] }), '已导入 0 个，跳过 1 个');
});

test('the state keeps what the plugin says about truncated accounts and the real totals of the model lists', () => {
  setLocale('zh-CN');
  const accounts = Array.from({ length: 3 }, (_, i) => wireAccount({ accountId: `wb-${i}` }));
  const state = normalizeState({
    accounts,
    accountsTruncated: true,
    accountsTotal: 151,
    models: { count: 161, enabled: 161, unpriced: ['a', 'b'], unpricedCount: 120, offline: ['x'], offlineCount: 159 },
  });
  assert.equal(state.accountsTruncated, true);
  assert.equal(state.accountsTotal, 151);
  assert.equal(state.models.unpricedCount, 120);
  assert.equal(state.models.offlineCount, 159);
  assert.deepEqual(overviewStats(state), { accounts: 151, attention: 0, models: 161, enabled: 161, unpriced: 120, offline: 159 }, 'the totals, not the list lengths');
  assert.equal(accountsNotice(state), '共 151 个账号，只显示前 3 个');

  // 没截断：总数就是列出来的个数，没有提示
  const plain = normalizeState({ accounts });
  assert.equal(plain.accountsTruncated, false);
  assert.equal(plain.accountsTotal, 3);
  assert.equal(accountsNotice(plain), '');
  // 总数比列出来的多、但没带标志：也算截断；总数比列出来的少（不该发生）：以列出来的为准
  assert.equal(normalizeState({ accounts, accountsTotal: 9 }).accountsTruncated, true);
  assert.equal(normalizeState({ accounts, accountsTotal: 1 }).accountsTotal, 3);
  for (const bad of ['151', -5, null, Number.NaN, {}, [], true]) {
    assert.equal(normalizeState({ accounts, accountsTotal: bad }).accountsTotal, 3, String(bad));
  }
  // 带着标志但没有总数（状态收到最紧时可能这样）：照实说列了几个；一个都没列出就说列不出来
  assert.equal(accountsNotice(normalizeState({ accounts, accountsTruncated: true })), '账号太多，只显示前 3 个');
  assert.equal(accountsNotice(normalizeState({ accounts: [], accountsTruncated: true })), '账号太多，这里列不出来');
  assert.equal(accountsNotice(normalizeState({ accounts: [], accountsTruncated: true, accountsTotal: 40 })), '共 40 个账号，只显示前 0 个');
  assert.equal(normalizeState({ accounts, accountsTruncated: 'yes' }).accountsTruncated, false, 'only true counts');

  // 模型列表的总数：缺了（旧版插件）用列出来的个数，比列出来的还少也不低于列出来的
  const bare = normalizeState({ models: { unpriced: ['a', 'b', 'c'], offline: ['x'] } }).models;
  assert.deepEqual([bare.unpricedCount, bare.offlineCount], [3, 1]);
  assert.equal(normalizeState({ models: { unpriced: ['a', 'b', 'c'], unpricedCount: 1 } }).models.unpricedCount, 3);
  for (const bad of ['9', -1, null, Number.NaN, {}]) {
    assert.equal(normalizeState({ models: { unpriced: ['a'], unpricedCount: bad } }).models.unpricedCount, 1, String(bad));
  }
  assert.equal(unlistedCount(120, 10), 110);
  assert.equal(unlistedCount(10, 10), 0);
  assert.equal(unlistedCount(5, 10), 0);
  assert.equal(unlistedNote(120, 10), '还有 110 个没列出');
  assert.equal(unlistedNote(10, 10), '');
  assert.equal(unlistedNote(120, 0), '还有 120 个没列出', 'a tight state lists no ids at all');
});

test('an import result marks the entries that replaced a credential and shows every skip reason as the plugin wrote it', () => {
  setLocale('zh-CN');
  const reasons = ['缺少 accessToken', '凭证必须是 JSON 对象', '和前面的账号是同一个（uid 相同）', 'accessToken 含有空白或控制字符', 'uid 含有不允许的字符', '已有更新的凭证，没有覆盖'];
  const result = normalizeImportResult({
    imported: [
      { accountId: 'wb-n1', nickname: '昵称一', site: 'cn', replaced: true },
      { accountId: 'wb-n2', nickname: '', site: 'intl' },
      { accountId: 'wb-n3', nickname: 'x', site: 'cn', replaced: 'yes' },
    ],
    skipped: reasons.map((reason, i) => ({ index: i + 3, reason })),
  });
  assert.deepEqual(result.imported.map((item) => item.replaced), [true, false, false], 'only true counts as an update');
  assert.deepEqual(result.skipped.map((item) => item.reason), reasons, 'the reasons are not rewritten');
  assert.deepEqual(result.skipped.map((item) => item.index + 1), [4, 5, 6, 7, 8, 9]);

  // 位置从 0 开始：一批里的第一项在插件那里是 0，给人看的是「第 1 项」
  assert.equal(sourceLabel({ source: 'x', position: 0, count: 2 }), 'x · 第 1 项');
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: 'x' }] }).skipped[0].index, 0, 'zero is a real position');
  for (const bad of [undefined, null, -1, 1.5, '2', Number.NaN, Infinity, {}, []]) {
    assert.equal(normalizeImportResult({ skipped: [{ index: bad, reason: 'x' }] }).skipped[0].index, -1, String(bad));
  }

  // 插件写的原因最长 120 个字，一个字都不能少；特别长的才截到 500
  const long = '长'.repeat(120);
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: long }] }).skipped[0].reason, long);
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: '长'.repeat(800) }] }).skipped[0].reason.length, 500);
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: '' }, { index: 1 }] }).skipped.map((item) => item.reason).join('|'), '未说明原因|未说明原因');
  // 兜底：原因里万一有令牌样的片段，仍然抹掉
  assert.equal(normalizeImportResult({ skipped: [{ index: 0, reason: 'bad Bearer abcdefghijklmnop12345' }] }).skipped[0].reason, 'bad Bearer ***');
  setLocale('en-US');
  assert.equal(sourceLabel({ source: 'x', position: 2, count: 5 }), 'x · Item 3');
  setLocale('zh-CN');
});

test('the sync toast gives the three numbers and then whatever the plugin note adds', () => {
  setLocale('zh-CN');
  // 插件的说明里不再重复这三个数：没有说明就只有数字
  assert.equal(syncMessage({ added: 1, existing: 40, offline: 39, note: '' }), '新增 1 个，已有 40 个，上游已下线 39 个');
  assert.equal(syncMessage({ added: 0, existing: 41, offline: 0, note: '' }), '新增 0 个，已有 41 个，上游已下线 0 个');
  // 说明（比如目录名额不够）接在后面，一个字不改
  assert.equal(
    syncMessage({ added: 2, existing: 5, offline: 0, note: '宿主模型目录只剩 2 个名额，还有 3 个没能登记' }),
    '新增 2 个，已有 5 个，上游已下线 0 个。宿主模型目录只剩 2 个名额，还有 3 个没能登记',
  );
  // 同步还在后台进行：三个数都是 0，只说插件的说明，不写「新增 0 个，已有 0 个……」
  assert.equal(syncMessage({ added: 0, existing: 0, offline: 0, note: '同步还在后台进行，稍后刷新看结果' }), '同步还在后台进行，稍后刷新看结果');
  assert.equal(syncMessage({ added: 0, existing: 0, offline: 0, note: '' }), '新增 0 个，已有 0 个，上游已下线 0 个');
  setLocale('en-US');
  assert.equal(syncMessage({ added: 2, existing: 5, offline: 0, note: '多出来的一段' }), '2 added, 5 already there, 0 offline upstream. 多出来的一段');
  setLocale('zh-CN');
});

test('every text the logic can produce has an English translation', () => {
  setLocale('en-US');
  const texts = [
    ...SITES.map(siteLabel),
    ...['ok', 'expiring', 'reauth', 'error', 'unregistered', ''].map((s) => accountStatusTag(s).label),
    ...['expiring', 'reauth', 'unregistered'].map((s) => accountStatusNote({ status: s, statusNote: '' })),
    ...['pending', 'done', 'failed', 'expired', 'cancelled'].map(loginEndedTitle),
    ...[true, false].flatMap((hostSupport) =>
      [true, false].flatMap((registered) => {
        const health = pluginHealth({ version: '', sdkVersion: '', hostSupport, registered, note: '' });
        return [health.headline, health.detail];
      }),
    ),
    poolHoldTitle({ minutes: 30 }),
    poolHoldHint(),
    ...[-20_000, 20_000, -5 * MINUTE, 5 * MINUTE, -3 * HOUR, 3 * HOUR, -2 * DAY, 2 * DAY].map((d) => relativeTime(at(d), NOW)),
    expiryView(at(-HOUR), NOW).text,
    ...[15, 60, 90, 1440].map(formatMinutes),
    lastSyncView(normalizeState(null).models, NOW).label,
    lastSyncView({ ...normalizeState(null).models, lastSyncAt: at(0), lastSyncOk: true }, NOW).label,
    lastSyncView({ ...normalizeState(null).models, lastSyncAt: at(0), lastSyncOk: false }, NOW).label,
    syncSummary({ added: 1, existing: 2, offline: 3, note: '' }),
    ...['error', 'warn', 'info'].map(levelLabel),
    validateSettings({ autoSync: true, syncIntervalMinutes: 1, refreshAheadMinutes: 1, loginProxyChannelId: 'x' }).errors.syncIntervalMinutes,
    validateSettings({ autoSync: true, syncIntervalMinutes: 60, refreshAheadMinutes: 60, loginProxyChannelId: 'x' }).errors.loginProxyChannelId,
    ...['', '{', '[]', '7', '[1]', 'null', '{"a":1}\n{"b":1}'].map((text) => precheckImport(text).error).filter(Boolean),
    ...precheckImport('{"uid":"1"}').warnings,
    precheckImport(`{"accounts":[],"accessToken":"x"}`).error,
    precheckImport('x'.repeat(PASTE_MAX_CHARS + 1)).error,
    accountsNotice({ accounts: [1, 2], accountsTruncated: true, accountsTotal: 5 }),
    accountsNotice({ accounts: [1, 2], accountsTruncated: true, accountsTotal: 0 }),
    accountsNotice({ accounts: [], accountsTruncated: true, accountsTotal: 0 }),
    unlistedNote(120, 10),
    sourceLabel({ source: 'x', position: 0, count: 2 }),
    syncMessage({ added: 1, existing: 2, offline: 3, note: '' }),
    importSummary({ imported: [{}], skipped: [] }),
    importSummary({ imported: [{}], skipped: [{}] }),
    normalizeImportResult({ skipped: [{ index: 0 }] }).skipped[0].reason,
    failureText({ message: '' }),
  ];
  assert.ok(texts.length > 40);
  for (const text of texts) {
    assert.ok(text, 'a text was empty');
    assert.ok(!HAN.test(text), `no English translation for: ${text}`);
  }
  setLocale('zh-CN');
});

/* ---------- 与插件的约定：命令名和入参 ---------- */

/** 把 `@/api/plugins` 和 `@/utils/http` 换成记录调用的替身，打包真正的 src/api/workbuddy.ts */
async function loadClient() {
  const result = await build({
    stdin: {
      contents: `export * from './src/api/workbuddy'; export { setLocale } from './src/i18n';`,
      resolveDir: process.cwd(),
      loader: 'ts',
    },
    bundle: true,
    write: false,
    format: 'esm',
    platform: 'node',
    alias: { '@': path.resolve('src') },
    plugins: [
      {
        name: 'stubs',
        setup(b) {
          b.onResolve({ filter: /^@\/api\/plugins$/ }, () => ({ path: 'plugins', namespace: 'stub' }));
          b.onResolve({ filter: /^@\/utils\/http$/ }, () => ({ path: 'http', namespace: 'stub' }));
          b.onLoad({ filter: /^plugins$/, namespace: 'stub' }, () => ({
            contents: `export const pluginsApi = { moduleRpc: async (id, command, payload) => globalThis.__rpc(id, command, payload) };`,
            loader: 'js',
          }));
          b.onLoad({ filter: /^http$/, namespace: 'stub' }, () => ({
            contents: `export class ApiError extends Error { constructor(code, message, status, data) { super(message); this.code = code; this.status = status; this.data = data; } }`,
            loader: 'js',
          }));
        },
      },
    ],
  });
  return import(`data:text/javascript;base64,${Buffer.from(result.outputFiles[0].text).toString('base64')}`);
}

test('each panel call goes to the command the plugin declares, with the payload the contract says', async () => {
  const api = await loadClient();
  const calls = [];
  globalThis.__rpc = async (id, command, payload) => {
    calls.push({ id, command, payload });
    return { ok: true };
  };
  const client = api.workbuddyClient();
  const settings = { autoSync: true, syncIntervalMinutes: 360, refreshAheadMinutes: 60, loginProxyChannelId: '', allowDataUse: true };

  await client.panelState();
  await client.loginStart('intl');
  await client.loginCheck('login-1');
  await client.loginCancel('login-1');
  await client.accountImport('{"a":1}');
  await client.accountImport('{"a":1}', 'workbuddy');
  await client.accountRefresh('wb-1');
  await client.accountCheck('wb-1');
  await client.accountRemove('wb-1');
  await client.accountRemove('wb-1', true);
  await client.accountRegister('wb-1');
  await client.modelsSync();
  await client.modelsSync(true);
  await client.settingsSave(settings);

  assert.deepEqual(
    calls.map(({ command, payload }) => [command, payload]),
    [
      ['panel.state', undefined],
      ['login.start', { site: 'intl' }],
      ['login.check', { loginId: 'login-1' }],
      ['login.cancel', { loginId: 'login-1' }],
      ['account.import', { text: '{"a":1}' }],
      ['account.import', { text: '{"a":1}', site: 'workbuddy' }],
      ['account.refresh', { accountId: 'wb-1' }],
      ['account.check', { accountId: 'wb-1' }],
      ['account.remove', { accountId: 'wb-1', keepHost: false }],
      ['account.remove', { accountId: 'wb-1', keepHost: true }],
      ['account.register', { accountId: 'wb-1' }],
      ['models.sync', { force: false }],
      ['models.sync', { force: true }],
      ['settings.save', settings],
    ],
  );
  assert.ok(calls.every((call) => call.id === 'workbuddy'), 'the plugin id defaults to workbuddy');
  assert.equal(api.WORKBUDDY_PLUGIN_ID, 'workbuddy');

  calls.length = 0;
  await api.workbuddyClient('other-id').panelState();
  assert.equal(calls[0].id, 'other-id');

  // settings.json 里声明的命令就是这些：读一条，写十条，面板不会调用别的
  const declared = new Set(['panel.state', 'login.start', 'login.check', 'login.cancel', 'account.import', 'account.refresh', 'account.check', 'account.remove', 'account.register', 'models.sync', 'settings.save']);
  const source = readFileSync('src/api/workbuddy.ts', 'utf8');
  const used = new Set([...source.matchAll(/call(?:<[^>]*>)?\('([a-z.]+)'/g)].map((m) => m[1]));
  assert.deepEqual([...used].sort(), [...declared].sort());
});

test('what the plugin returns is passed on only when it has the shape of an answer', async () => {
  const api = await loadClient();
  const client = api.workbuddyClient();
  const failure = { ok: false, code: 'invalid', message: '间隔太短', field: 'syncIntervalMinutes' };
  globalThis.__rpc = async () => failure;
  const result = await client.settingsSave({ autoSync: true, syncIntervalMinutes: 1, refreshAheadMinutes: 60, loginProxyChannelId: '', allowDataUse: false });
  assert.deepEqual(result, failure);
  assert.equal(api.isFailure(result), true);
  globalThis.__rpc = async () => ({ ok: true, settings: {} });
  assert.equal(api.isFailure(await client.panelState()), false);

  for (const odd of [null, undefined, 'ok', 7, [], [{ ok: true }], {}, { ok: 'yes' }, { success: true }]) {
    globalThis.__rpc = async () => odd;
    await assert.rejects(
      client.panelState(),
      (error) => error.code === 'PLUGIN_RPC_INVALID_RESPONSE' && error.status === undefined,
      JSON.stringify(odd),
    );
  }
  // 传输层的错误（插件没启动、命令被拒）原样抛出，由调用方和全局拦截器处理
  const transport = Object.assign(new Error('boom'), { code: 'PLUGIN_RPC_FORBIDDEN', status: 403 });
  globalThis.__rpc = async () => {
    throw transport;
  };
  await assert.rejects(client.panelState(), (error) => error === transport);
});

/* ---------- 与真实插件的输出核对 ---------- */

/*
 * tests/fixtures/workbuddy/ 里的夹具是真实插件（dev.starry.workbuddy 1.0.0，SDK 1.1）的 PanelService 自己的输出：
 * 一个 JUnit 测试在草稿副本里用控制台真正的 workbuddyClient 生成的请求驱动真的 PanelService，把每条命令的原始回复落盘，
 * 再挑出小的提交到这里。
 *   state.json            panel.state 的回复（12 个账号：正常 / 即将过期 / 出错 / 被上游限制 / 需要重新登录 / 未登记 / 孤儿 / 企业 /
 *                         静态 Key / 国际站 / 旧桌面端国际版 / 没有昵称；5 个登录；模型有未定价和已下线；带「×N」的活动；
 *                         allowDataUse 打开）
 *   state-hold.json       号池因 15 分钟内两个账号被上游限制而暂停派发时的回复（plugin.hold 里有剩余秒数，plugin.note 里有暂停那一句）
 *   state-truncated.json  状态放不下时的回复（accountsTruncated / accountsTotal / unpricedCount / offlineCount）。整份有 54 KB，
 *                         这里把账号和活动裁到 3 条，其余键原样
 *   plugin-notes.json     几种情形下回复里的 plugin 对象：没有暂停 / 一个账号被限制 / 暂停 30、20、1 分钟 / 暂停到期 / 恢复 /
 *                         暂停加网关没能注册 / 网关没能注册（plugin.hold 只在暂停期间有）
 *   account-states.json   几种情形下回复里的 accounts 数组：被限制 / 限制还剩 1 小时 / 限制到期 / 被限制又需要重新登录 /
 *                         没有刷新令牌（正常、即将过期）/ 刷新令牌被拒但访问令牌还在用 / 导入替换了坏掉的账号之后
 *   replies.json          其余每条命令的回复，成功的和失败的，原样
 *   plugin-settings.json  插件的 web/settings.json
 * 唯一改动的是插件测试里假的登录 state 值（STATE-SECRET-0001 → STATE-FIXTURE-0001），别的一个字都没动。插件改了回复的形状，
 * 就用新的输出重新生成这些夹具，再看这里哪条断言不成立：那就是控制台要跟着改的地方。
 */
const fixture = (name) => JSON.parse(readFileSync(`tests/fixtures/workbuddy/${name}`, 'utf8'));
const ISO_STAMP = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$/;

/** 一份 JSON 里所有键的路径（数组按 [] 合并它的元素） */
function keyPaths(value, prefix = '', out = new Set()) {
  if (Array.isArray(value)) {
    value.forEach((item) => keyPaths(item, `${prefix}[]`, out));
  } else if (value && typeof value === 'object') {
    for (const [key, item] of Object.entries(value)) {
      out.add(prefix ? `${prefix}.${key}` : key);
      keyPaths(item, prefix ? `${prefix}.${key}` : key, out);
    }
  }
  return out;
}

/** normalised 里没有、raw 里有的键路径（ok 是回复的成败标志，不进界面数据，有意不留） */
const lostKeys = (rawValue, normalised, intentional = ['ok']) => {
  const kept = keyPaths(JSON.parse(JSON.stringify(normalised)));
  return [...keyPaths(rawValue)].filter((path) => !kept.has(path) && !intentional.includes(path));
};

const REAL_STATES = ['state.json', 'state-hold.json', 'state-truncated.json'];
/** 被上游限制的账号的说明都以这句开头；后面写怎么提前恢复、最迟多久后自动再放一个请求去试探（「约 N 小时后」随时间变） */
const RESTRICTED_NOTE = '被上游限制，已不再派请求给它；';

test('real plugin: no key of the state is dropped and every field has the type the console reads', () => {
  setLocale('zh-CN');
  for (const name of REAL_STATES) {
    const reply = fixture(name);
    const state = normalizeState(reply);
    assert.deepEqual(lostKeys(reply, state), [], `${name}: keys dropped by normalizeState`);
    assert.equal(reply.ok, true);
    assert.equal(state.plugin.version, '1.0.0');
    assert.equal(typeof state.plugin.hostSupport, 'boolean');
    assert.equal(typeof state.plugin.registered, 'boolean');
    assert.deepEqual(state.vendor, { name: 'WorkBuddy', modelPrefix: 'workbuddy-' });
    assert.deepEqual(state.settings, reply.settings, 'the five settings pass through unchanged');
    assert.deepEqual(Object.keys(reply.settings), ['autoSync', 'syncIntervalMinutes', 'refreshAheadMinutes', 'loginProxyChannelId', 'allowDataUse']);
    assert.equal(state.accounts.length, reply.accounts.length, 'no account is dropped');
    assert.equal(state.logins.length, reply.logins.length, 'no login is dropped');
    assert.equal(state.activity.length, reply.activity.length, 'no activity row is dropped');
    for (const account of state.accounts) {
      for (const key of ['accountId', 'uid', 'nickname', 'site', 'realm', 'status', 'statusNote', 'expiresAt', 'lastRefreshAt', 'lastUsedAt']) {
        assert.equal(typeof account[key], 'string', `${account.accountId}.${key}`);
      }
      assert.equal(typeof account.enterprise, 'boolean');
      assert.equal(typeof account.hostRegistered, 'boolean');
      assert.equal(typeof account.models, 'number');
      assert.ok(account.credits === null || ['remaining', 'total'].every((key) => typeof account.credits[key] === 'number'));
    }
  }
});

test('real plugin: statuses, sites, realms, levels and login states are the ones the console knows, and timestamps are ISO-8601 or null', () => {
  for (const name of REAL_STATES) {
    const reply = fixture(name);
    for (const account of reply.accounts) {
      assert.ok(['ok', 'expiring', 'reauth', 'error', 'unregistered'].includes(account.status), account.status);
      assert.ok(SITES.includes(account.site), account.site);
      assert.ok(['cn', 'global'].includes(account.realm), account.realm);
    }
    for (const login of reply.logins) {
      assert.ok(['pending', 'done', 'failed', 'expired', 'cancelled'].includes(login.status), login.status);
      assert.ok(SITES.includes(login.site), login.site);
      assert.equal('authUrl' in login, login.status === 'pending', 'an authUrl only on a pending login');
      if (login.status === 'pending') assert.notEqual(authLink(login.authUrl), null, 'the authorization link is a safe http(s) address');
    }
    for (const event of reply.activity) assert.ok(['info', 'warn', 'error'].includes(event.level), event.level);
    const stamps = [
      ...reply.accounts.flatMap((a) => [a.expiresAt, a.lastRefreshAt, a.lastUsedAt, a.credits?.checkedAt]),
      ...reply.logins.flatMap((l) => [l.startedAt, l.expiresAt]),
      ...reply.activity.map((e) => e.at),
      reply.models.lastSyncAt,
    ].filter((stamp) => stamp !== undefined);
    assert.ok(stamps.length > 10);
    for (const stamp of stamps) {
      assert.ok(stamp === null || ISO_STAMP.test(stamp), `not ISO-8601: ${stamp}`);
      if (stamp !== null) assert.notEqual(parseTime(stamp), null, stamp);
    }
  }
});

test('real plugin: the rows, the overview and the texts the plugin wrote come out as they should', () => {
  setLocale('zh-CN');
  const reply = fixture('state.json');
  const state = normalizeState(reply);
  const now = Date.parse('2026-11-10T04:00:30Z');
  const rows = Object.fromEntries(accountRows(state.accounts, now).map((row) => [row.accountId, row]));

  assert.equal(rows['wb-10001'].tag.label, '正常');
  assert.equal(rows['wb-10001'].credits.text, '80 / 100');
  assert.equal(rows['wb-ent1'].enterprise, true);
  assert.equal(rows['wb-ent1'].credits.text, '1,250 / 5,000');
  assert.equal(rows['wb-ent1'].credits.tone, 'ok');
  assert.equal(rows['wb-err1'].tag.label, '异常');
  assert.equal(rows['wb-err1'].credits.tone, 'empty');
  assert.equal(rows['wb-err1'].note, '余额接口返回 502：上游暂时不可用', 'the plugin note is shown as written');
  // 被上游限制的账号：插件把它标成 error，并写明原因、怎么提前恢复、最迟什么时候再放一个请求去试探；刷新令牌、检查余额两个按钮都留着
  // （检查余额成功才解除；刷新令牌不解除，但刷新本身是正常操作）
  assert.equal(rows['wb-restr1'].tag.label, '异常');
  assert.ok(rows['wb-restr1'].note.startsWith(RESTRICTED_NOTE), rows['wb-restr1'].note);
  assert.equal(rows['wb-restr1'].note, normalizeState(reply).accounts.find((a) => a.accountId === 'wb-restr1').statusNote, 'shown as written');
  assert.equal(rows['wb-restr1'].attention, true);
  assert.deepEqual(rows['wb-restr1'].actions, { refresh: true, check: true, register: false, relogin: false });
  assert.deepEqual(rows['wb-reauth1'].actions, { refresh: false, check: true, register: false, relogin: true });
  assert.deepEqual(rows['wb-unreg1'].actions, { refresh: true, check: true, register: true, relogin: false });
  assert.equal(rows['wb-unreg1'].tag.label, '未登记');
  assert.equal(rows['wb-orphan1'].tag.label, '需要重新登录', 'an orphan is a reauth account without credentials');
  assert.equal(rows['wb-orphan1'].expiry.text, '—');
  assert.equal(rows['wb-orphan1'].credits, null);
  assert.equal(rows['wb-nonick'].title, 'wb-nonick', 'an account without a nickname is shown by its id');
  assert.equal(rows['wb-apikey-2915657699c4'].expiry.text, '—', 'a static key has no expiry');
  assert.equal(rows['wb-apikey-2915657699c4'].tag.label, '正常');
  assert.equal(rows['wb-glob1'].siteText, '官方国际站');
  assert.equal(rows['wb-legacy1'].siteText, '旧桌面端国际版');
  assert.equal(rows['wb-soon1'].tag.label, '即将过期');
  assert.equal(rows['wb-soon1'].note, '访问令牌快到期了，会自动刷新');
  assert.equal(rows['wb-soon1'].expiry.text, '10 分钟后');
  assert.equal(rows['wb-soon1'].expiry.expired, false);
  assert.equal(rows['wb-10001'].credits.checkedText, '刚刚');

  assert.equal(state.accountsTruncated, false);
  assert.equal(accountsNotice(state), '');
  assert.deepEqual(overviewStats(state), { accounts: 12, attention: 5, models: 43, enabled: 42, unpriced: 3, offline: 41 });
  assert.equal(catalogFull(state.models), false);
  assert.equal(state.models.hostCatalogRoom, 457);
  assert.equal(lastSyncView(state.models, now).tone, 'ok');
  assert.equal(pluginHealth(state.plugin).headline, '运行中');
  assert.equal(pluginHealth(state.plugin).hold, null, 'one restricted account does not pause the pool');
  assert.deepEqual(pendingLogins(state.logins).map((login) => login.site).sort(), ['cn', 'intl']);
  assert.equal(state.logins.find((login) => login.status === 'done').accountId, 'wb-10001');
  assert.ok(activityRows(state.activity, now).some((row) => row.text.endsWith('×3')), 'a repeated event carries the plugin ×N');

  // 插件写的每一段话，面板的兜底都不改一个字
  const texts = [reply.plugin.note, reply.models.lastSyncNote, ...reply.accounts.map((a) => a.statusNote), ...reply.logins.map((l) => l.message), ...reply.activity.map((e) => e.text)];
  assert.ok(texts.length > 30);
  for (const text of texts) assert.equal(safeText(text, 1000), text.trim(), `the scrubber changed: ${text}`);
});

test('real plugin: a state that did not fit is read as truncated and the counts are the totals', () => {
  setLocale('zh-CN');
  const reply = fixture('state-truncated.json');
  const state = normalizeState(reply);
  assert.equal(reply.accountsTruncated, true);
  assert.equal(reply.accountsTotal, 151);
  assert.equal(state.accounts.length, 3);
  assert.equal(state.accountsTruncated, true);
  assert.equal(state.accountsTotal, 151);
  assert.equal(accountsNotice(state), '共 151 个账号，只显示前 3 个');
  assert.equal(state.models.unpricedCount, 120, 'the plugin lists 10 ids of 120');
  assert.equal(state.models.unpriced.length, 10);
  assert.equal(state.models.offlineCount, 159);
  assert.equal(state.models.offline.length, 10);
  assert.deepEqual(overviewStats(state), { accounts: 151, attention: 2, models: 161, enabled: 161, unpriced: 120, offline: 159 });
  assert.equal(unlistedNote(state.models.unpricedCount, state.models.unpriced.length), '还有 110 个没列出');
  assert.equal(unlistedNote(state.models.offlineCount, state.models.offline.length), '还有 149 个没列出');
});

test('real plugin: a pool hold arrives in plugin.note, counts down by the minute and is read as a hold', () => {
  setLocale('zh-CN');
  const reply = fixture('state-hold.json');
  const state = normalizeState(reply);
  const now = Date.parse('2026-11-10T04:00:30Z');
  const health = pluginHealth(state.plugin);

  // 15 分钟内两个不同的账号被限制：号池暂停 30 分钟，没被限制的账号也不派请求；hostSupport / registered 的含义不变
  assert.equal(reply.plugin.note, '上游限制了账号，派发已暂停 30 分钟');
  assert.equal(state.plugin.note, reply.plugin.note, 'the note reaches the panel unchanged');
  assert.equal(reply.plugin.hostSupport, true);
  assert.equal(reply.plugin.registered, true);
  assert.deepEqual(health.hold, { minutes: 30 });
  assert.equal(health.tone, 'warn', 'no green light while dispatch is paused');
  assert.equal(health.detail, '已向宿主注册', 'the hold line is not repeated in the detail');
  assert.equal(poolHoldTitle(health.hold), reply.plugin.note, 'the console says what the plugin said');
  // 暂停的秒数在 plugin.hold 里（只在暂停期间有）：控制台以它为准，不靠解析 note 里的中文；note 里的分钟数和它一致
  assert.deepEqual(reply.plugin.hold, { remainingSeconds: 1800 });
  assert.deepEqual(state.plugin.hold, { remainingSeconds: 1800 });
  assert.deepEqual(pluginHealth({ ...state.plugin, note: '' }).hold, { minutes: 30 }, 'read from plugin.hold alone');
  assert.deepEqual(pluginHealth({ ...state.plugin, hold: null }).hold, { minutes: 30 }, 'and from the note alone, as an older plugin writes it');
  assert.equal(pluginHealth({ ...state.plugin, note: '' }).detail, '已向宿主注册');
  const rows = accountRows(state.accounts, now);
  assert.deepEqual(rows.map((row) => row.status).sort(), ['error', 'error', 'ok']);
  for (const row of rows.filter((item) => item.status === 'error')) {
    assert.ok(row.note.startsWith(RESTRICTED_NOTE), row.note);
    assert.deepEqual(row.actions, { refresh: true, check: true, register: false, relogin: false });
  }
  assert.equal(overviewStats(state).attention, 2);
  assert.ok(activityRows(state.activity, now).some((row) => row.text.startsWith('15 分钟内已有 2 个账号被上游限制，暂停全部派发 30 分钟')));

  // 剩余分钟数向上取整、至少 1；到期后自己结束，note 回到空；一个账号被限制、已恢复的时候也没有暂停
  const notes = fixture('plugin-notes.json');
  const holdOf = (key) => pluginHealth(normalizeState({ plugin: notes[key] }).plugin).hold;
  assert.deepEqual(['hold30', 'hold20', 'hold1'].map(holdOf), [{ minutes: 30 }, { minutes: 20 }, { minutes: 1 }]);
  assert.deepEqual(['none', 'oneRestricted', 'holdExpired', 'recovered', 'registrationFailure'].map(holdOf), [null, null, null, null, null]);
  for (const key of ['none', 'oneRestricted', 'holdExpired', 'recovered']) assert.equal(notes[key].note, '', key);
  // plugin.hold 只在暂停期间有；秒数向上取整成分钟（30 秒 → 1 分钟），和 note 里的分钟数一致
  assert.deepEqual(['hold30', 'hold20', 'hold1', 'holdWithRegistrationFailure'].map((key) => notes[key].hold), [{ remainingSeconds: 1800 }, { remainingSeconds: 1200 }, { remainingSeconds: 30 }, { remainingSeconds: 1800 }]);
  for (const key of ['none', 'oneRestricted', 'holdExpired', 'recovered', 'registrationFailure']) assert.equal('hold' in notes[key], false, `${key}: no hold key outside a hold`);
  for (const key of ['hold30', 'hold20', 'hold1', 'holdWithRegistrationFailure']) {
    assert.equal(holdOf(key).minutes, Number(/暂停 (\d+) 分钟/.exec(notes[key].note)[1]), `${key}: the minutes agree with the note`);
  }
  assert.equal(lostKeys(notes.hold30, normalizeState({ plugin: notes.hold30 }).plugin, []).length, 0, 'no plugin key is dropped');

  // 网关没能注册：说明里是原因；暂停期间暂停那一句在前面，原因接在「；」后面，面板把两者分开
  assert.equal(notes.registrationFailure.registered, false);
  assert.equal(notes.holdWithRegistrationFailure.registered, false);
  assert.equal(notes.holdWithRegistrationFailure.note, `上游限制了账号，派发已暂停 30 分钟；${notes.registrationFailure.note}`);
  const both = pluginHealth(normalizeState({ plugin: notes.holdWithRegistrationFailure }).plugin);
  assert.deepEqual(both.hold, { minutes: 30 });
  assert.equal(both.headline, '未向宿主注册');
  assert.equal(both.detail, notes.registrationFailure.note);
  assert.equal(pluginHealth(normalizeState({ plugin: notes.registrationFailure }).plugin).detail, notes.registrationFailure.note);
  assert.equal(pluginHealth(normalizeState({ plugin: notes.registrationFailure }).plugin).hold, null);

  // health 命令（带 restrictions）不是面板命令：控制台不调它，插件也没有把它列进面板能调的命令
  const declared = fixture('plugin-settings.json').rpc;
  assert.ok(![...declared.read, ...declared.write].includes('health'));
  assert.ok(!/'health'/.test(readFileSync('src/api/workbuddy.ts', 'utf8')));
});

test('real plugin: restricted, flagged and heads-up accounts read the way the plugin means them', () => {
  setLocale('zh-CN');
  const states = fixture('account-states.json');
  const now = Date.parse('2026-11-10T04:00:30Z');
  const rowsOf = (key) => accountRows(normalizeState({ accounts: states[key] }).accounts, now);
  const only = (key) => {
    const rows = rowsOf(key);
    assert.equal(rows.length, 1, key);
    return rows[0];
  };

  // 被上游限制：状态是 error（从限制闸推出来的，不是账号自己的标志），说明写明怎么提前恢复、最迟多久后自动再试探
  const restricted = only('restricted');
  assert.equal(restricted.status, 'error');
  assert.equal(restricted.tag.label, '异常');
  assert.ok(restricted.note.startsWith(RESTRICTED_NOTE), restricted.note);
  assert.match(restricted.note, /重新登录、导入新的凭证，或「检查」时余额接口正常，即可恢复/);
  assert.match(restricted.note, /约 6 小时后会自动再放一个请求去试探/);
  assert.match(restricted.note, /上游业务码 11140/);
  assert.equal(restricted.attention, true);
  assert.deepEqual(restricted.actions, { refresh: true, check: true, register: false, relogin: false });
  assert.match(only('restrictedFiveHours').note, /约 1 小时后会自动再放一个请求去试探/, 'the countdown moves with time');
  // 限制到期自己解除：账号回到它自己的状态
  const expired = only('flagExpired');
  assert.deepEqual([expired.status, expired.note, expired.attention, expired.tag.label], ['ok', '', false, '正常']);
  // 需要重新登录比被限制更根本：显示 reauth 和重新登录的那句
  const outranked = only('restrictedReauth');
  assert.equal(outranked.status, 'reauth');
  assert.ok(!outranked.note.startsWith(RESTRICTED_NOTE), outranked.note);
  assert.deepEqual(outranked.actions, { refresh: false, check: true, register: false, relogin: true });

  // 正常 / 即将过期的账号也会带一句提醒：它们是插件特意写的
  const noRefresh = Object.fromEntries(rowsOf('noRefreshToken').map((row) => [row.accountId, row]));
  assert.equal(noRefresh['wb-norefresh'].status, 'ok');
  assert.equal(noRefresh['wb-norefresh'].note, '这个账号没有刷新令牌，访问令牌到期后需要重新登录');
  assert.equal(noRefresh['wb-norefresh2'].status, 'expiring');
  assert.equal(noRefresh['wb-norefresh2'].note, '这个账号没有刷新令牌，访问令牌到期后需要重新登录', 'the plugin note replaces the generic expiring text');
  assert.equal(noRefresh['wb-norefresh2'].expiry.text, '20 分钟后');
  assert.equal(Object.values(noRefresh).find((row) => row.accountId.startsWith('wb-apikey-')).note, '', 'a static key has nothing to warn about');
  const rejected = only('refreshRejected');
  assert.equal(rejected.status, 'ok');
  assert.equal(rejected.attention, false, 'the account still works, so it is not an attention state');
  assert.match(rejected.note, /^刷新令牌已被上游拒绝，访问令牌还在用；它到期前请重新登录/);
  // 这些提醒要直接写在账号那一行里，不能只藏在状态标签的提示气泡里
  const rowNote = readFileSync('src/components/workbuddy/WorkBuddyRowNote.vue', 'utf8');
  assert.match(rowNote, /<p v-if="row\.note" class="wb-note"/);
  assert.ok(!rowNote.includes('row.attention && row.note'));
  const accountsPage = readFileSync('src/views/accounts/AccountListView.vue', 'utf8');
  assert.match(accountsPage, /<WorkBuddyRowNote v-if="workbuddyRow\(row\)" :row="workbuddyRow\(row\)!" \/>/);

  // 导入替换了坏掉的账号之后：都正常了，没有残留的说明
  const afterImports = rowsOf('afterBrokenImports');
  assert.equal(afterImports.length, 4);
  assert.deepEqual([...new Set(afterImports.map((row) => `${row.status}|${row.note}`))], ['ok|']);
});

test('real plugin: no text it wrote names a Java class or an exception, shows a stack frame, or carries a token', () => {
  const texts = (value, out = []) => {
    if (typeof value === 'string') out.push(value);
    else if (Array.isArray(value)) value.forEach((item) => texts(item, out));
    else if (value && typeof value === 'object') Object.values(value).forEach((item) => texts(item, out));
    return out;
  };
  const withoutAuthUrl = (reply) => (reply.logins ? { ...reply, logins: reply.logins.map(({ authUrl, ...rest }) => rest) } : reply);
  const everything = [
    ...REAL_STATES.flatMap((name) => texts(withoutAuthUrl(fixture(name)))),
    ...texts(fixture('plugin-notes.json')),
    ...texts(fixture('account-states.json')),
    ...Object.values(fixture('replies.json')).flatMap((reply) => texts(withoutAuthUrl(reply))),
  ];
  assert.ok(everything.length > 400, `texts: ${everything.length}`);
  const leaks = everything.filter(
    (text) =>
      /\b[A-Z][A-Za-z0-9]*(?:Exception|Error)\b|\bat [a-z][\w.]*\.[A-Za-z]+\(|\bjava\.|\.java:\d|\bdev\.starry\b|\bjakarta\.|\breactor\./.test(text) ||
      /Bearer\s+[A-Za-z0-9]|\bck_[A-Za-z0-9]{6,}/.test(text),
  );
  assert.deepEqual(leaks, []);
});

const classify = (name) => {
  if (name.startsWith('login.start') || name.startsWith('login.check')) return 'login';
  if (name.startsWith('login.cancel') || name.startsWith('account.remove')) return 'plain';
  if (name.startsWith('import.')) return 'import';
  if (/^account\.(refresh|check|register)\./.test(name)) return 'account';
  if (name.startsWith('models.sync')) return 'sync';
  if (name.startsWith('settings.save')) return 'settings';
  throw new Error(`unclassified reply ${name}`);
};

test('real plugin: every command reply is read by the console, with no key dropped', () => {
  setLocale('zh-CN');
  const replies = fixture('replies.json');
  const names = Object.keys(replies);
  assert.ok(names.length >= 55, `replies: ${names.length}`);
  const seen = new Set();
  for (const name of names) {
    const reply = replies[name];
    if (reply.ok === false) {
      // 失败：只有 ok / code / message / 可选 field；代码在约定的六个里；面板显示的就是插件写的话
      assert.deepEqual(Object.keys(reply).filter((key) => !['ok', 'code', 'message', 'field'].includes(key)), [], name);
      assert.ok(['invalid', 'not-found', 'busy', 'upstream', 'host', 'unsupported'].includes(reply.code), `${name}: ${reply.code}`);
      assert.equal(failureText(reply), reply.message.trim(), name);
      assert.ok(reply.message.trim() && !/Exception|at dev\.starry|java\./.test(reply.message), `${name}: ${reply.message}`);
      seen.add('failure');
      continue;
    }
    assert.equal(reply.ok, true, name);
    const kind = classify(name);
    seen.add(kind);
    if (kind === 'login') {
      assert.deepEqual(Object.keys(reply).sort(), ['login', 'ok'], name);
      const login = normalizeLogin(reply.login);
      assert.notEqual(login, null, name);
      assert.deepEqual(lostKeys(reply.login, login, []), [], `${name}: login keys dropped`);
      assert.equal(login.status, reply.login.status);
      assert.equal(login.authUrl === '', reply.login.authUrl === undefined, `${name}: authUrl only while pending`);
    } else if (kind === 'plain') {
      assert.deepEqual(reply, { ok: true }, name);
    } else if (kind === 'import') {
      const result = normalizeImportResult(reply);
      assert.deepEqual(lostKeys(reply, result), [], `${name}: import keys dropped`);
      assert.equal(result.imported.length, reply.imported.length);
      assert.equal(result.skipped.length, reply.skipped.length);
      reply.skipped.forEach((item, i) => {
        assert.ok(Number.isInteger(item.index) && item.index >= 0, `${name}: the position is 0-based`);
        assert.equal(result.skipped[i].reason, item.reason, `${name}: the reason is shown verbatim`);
        assert.equal(sourceLabel({ source: 'x', position: item.index, count: 2 }), `x · 第 ${item.index + 1} 项`);
      });
      reply.imported.forEach((item, i) => {
        assert.equal(result.imported[i].replaced, item.replaced === true, `${name}: replaced`);
        assert.ok('replaced' in item ? item.replaced === true : true, 'the plugin only ever writes replaced:true');
        assert.ok(SITES.includes(item.site));
      });
    } else if (kind === 'account') {
      assert.deepEqual(Object.keys(reply).sort(), ['account', 'ok'], name);
      const account = normalizeAccount(reply.account);
      assert.notEqual(account, null, name);
      assert.deepEqual(lostKeys(reply.account, account, []), [], `${name}: account keys dropped`);
    } else if (kind === 'sync') {
      assert.deepEqual(Object.keys(reply).sort(), ['added', 'existing', 'note', 'offline', 'ok'], name);
      const result = normalizeSyncResult(reply);
      assert.deepEqual({ added: result.added, existing: result.existing, offline: result.offline, note: result.note }, { added: reply.added, existing: reply.existing, offline: reply.offline, note: reply.note });
      assert.ok(syncMessage(result).length > 0, name);
    } else if (kind === 'settings') {
      assert.deepEqual(Object.keys(reply).sort(), ['ok', 'settings'], name);
      assert.deepEqual(normalizeSettings(reply.settings), reply.settings, `${name}: the echoed settings survive normalisation unchanged`);
    }
  }
  for (const kind of ['login', 'plain', 'import', 'account', 'sync', 'settings', 'failure']) assert.ok(seen.has(kind), `no ${kind} reply in the fixtures`);

  // 设置校验失败：都点名了表单里的某一项（五个字段之一），控制台能落到那一项上
  for (const field of ['syncIntervalMinutes', 'refreshAheadMinutes', 'loginProxyChannelId', 'autoSync', 'allowDataUse']) {
    const failure = replies[`settings.save.bad.${field}`];
    assert.equal(failure.ok, false);
    assert.equal(failure.code, 'invalid');
    assert.equal(settingsFieldOf(failure.field), field);
  }
  // 插件规整保存下来的值回显：UUID 变小写；控制台把大写的输入当作没改动
  const changed = replies['settings.save.changed'].settings;
  assert.equal(changed.loginProxyChannelId, 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee');
  assert.equal(settingsEqual({ ...changed, loginProxyChannelId: 'AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE' }, changed), true);
  assert.deepEqual(validateSettings(changed).value, changed, 'what the plugin echoes also passes the console validation');
  // 保存成功后表单对齐到插件存下来的值（还原按钮和保存按钮各一处）
  const form = readFileSync('src/components/workbuddy/SettingsSection.vue', 'utf8');
  assert.equal(form.split('Object.assign(draft, saved.value)').length - 1, 2, 'both Restore and a successful Save align the draft with the stored settings');
  // 账号管理里的「删除」把插件里的凭证和宿主里的账号一起删（不带 keepHost）：只删宿主里的账号会把凭证留在插件里
  const composable = readFileSync('src/components/workbuddy/useWorkBuddy.ts', 'utf8');
  assert.match(composable, /client\.accountRemove\(account\.accountId, false\)/);
  assert.match(readFileSync('src/views/accounts/AccountListView.vue', 'utf8'), /workbuddy\.removeAccount\(/);
  // 宿主那头移除失败时，插件不会叫管理员去选一个控制台里没有的选项
  const hostFail = replies['account.remove.hostfail'].message;
  assert.ok(!hostFail.includes('保留宿主账号'), hostFail);
  assert.match(hostFail, /没有被移除.*再删一次/);
});

test('real plugin: what the plugin does with an import tells which skip reasons and flags the console must show', () => {
  setLocale('zh-CN');
  const replies = fixture('replies.json');
  // 位置从 0 开始：单个无效对象是第 0 项；混合导入里被跳过的从第 3 项（数组里的第 4 个）开始
  assert.deepEqual(replies['import.single.invalid'].skipped, [{ index: 0, reason: '缺少 accessToken' }]);
  assert.equal(Math.min(...replies['import.mixed'].skipped.map((item) => item.index)), 3);
  assert.deepEqual(normalizeImportResult(replies['import.single.invalid']).skipped.map((item) => item.index + 1), [1]);
  // 更新：replaced:true，只在替换了已有凭证时出现；已有更新的凭证时被跳过，原因原样显示
  assert.equal(replies['import.again.newer'].imported[0].replaced, true);
  assert.equal('replaced' in replies['import.mixed'].imported[0], false, 'a new account carries no replaced key');
  assert.equal(replies['import.again.older'].skipped[0].reason, '已有更新的凭证，没有覆盖');
  // 坏掉的账号（需要重新登录 / 出错）：粘贴来的凭证一定替换，哪怕过期得比现在的早；「已有更新的凭证」的保护只给好好的账号；
  // 孤儿没有凭证可替换，照常导入（没有 replaced）
  assert.deepEqual(replies['import.older.healthy'].skipped, [{ index: 0, reason: '已有更新的凭证，没有覆盖' }]);
  assert.deepEqual(replies['import.older.healthy'].imported, []);
  assert.deepEqual(replies['import.older.reauth'].imported.map((item) => item.replaced), [true]);
  assert.deepEqual(replies['import.older.error'].imported.map((item) => item.replaced), [true]);
  assert.equal('replaced' in replies['import.older.orphan'].imported[0], false);
  const mixed = normalizeImportResult(replies['import.older.batch']);
  assert.deepEqual(mixed.imported.map((item) => [item.accountId, item.replaced]), [['wb-broken1', true]]);
  assert.deepEqual(mixed.skipped.map((item) => item.index + 1), [1]);
  assert.equal(importSummary(mixed), '已导入 1 个，跳过 1 个');
  // 同步的回复：说明和数字重复就只念一遍；后台还在跑（三个数都是 0）只说插件的说明
  assert.equal(syncMessage(normalizeSyncResult(replies['models.sync.force'])), '新增 1 个，已有 40 个，上游已下线 39 个');
  assert.equal(syncMessage(normalizeSyncResult(replies['models.sync.ok'])), '新增 0 个，已有 41 个，上游已下线 39 个');
  assert.equal(syncMessage(normalizeSyncResult(replies['models.sync.background'])), '同步还在后台进行，稍后刷新看结果');
  assert.equal(normalizeImportResult(replies['import.again.older']).skipped[0].reason, '已有更新的凭证，没有覆盖');
  assert.deepEqual(normalizeImportResult(replies['import.again.batch']).imported.map((item) => item.replaced), [true, false]);
  // 站点：凭证里的 domain / realm 说了算，site 参数只在凭证里没有可判断的信息时才用；所以自动识别（不带 site）是对的，
  // 带着默认的 cn 导入国际站的凭证也不会被记成国内站
  assert.deepEqual(replies['import.domain.nosite'].imported.map((item) => item.site), ['intl', 'workbuddy']);
  assert.deepEqual(replies['import.domain.withsite.cn'].imported.map((item) => item.site), ['intl', 'workbuddy'], 'the domain beats a site parameter');
  assert.deepEqual(replies['import.site.intl'].imported.map((item) => item.site), ['intl'], 'a site parameter is used when the credentials say nothing');
  assert.deepEqual(replies['import.site.cn'].imported.map((item) => item.site), ['cn']);
  // 账号 id 全小写；uid 不合规（大写、点、@、太长、含 --）的，id 是 wb-<清洗后的小写前缀>--<原始 uid 的哈希前 8 位>；
  // 合规的 uid 就是 wb-<uid>。控制台原样用，不猜格式
  const shapes = normalizeImportResult(replies['import.ids.shapes']);
  const ids = shapes.imported.map((item) => item.accountId);
  assert.deepEqual(ids, replies['import.ids.shapes'].imported.map((item) => item.accountId));
  assert.deepEqual(ids.map((id) => id.replace(/--[0-9a-f]{8}$/, '')), [
    'wb-user_a_x',
    'wb-upper-123',
    `wb-${'x'.repeat(40)}`,
    'wb-user_a_x',
    'wb-plain--uid',
  ]);
  assert.deepEqual(ids.map((id) => /--[0-9a-f]{8}$/.test(id)), [true, true, true, false, true], 'only a uid that is not plain lower-case gets the hash suffix');
  for (const id of ids) assert.match(id, /^wb-[a-z0-9_-]{1,64}$/);
  assert.equal(new Set(ids).size, 5, 'ids that differ only by case or punctuation do not collide');
  assert.equal(importSiteParam('auto'), undefined);
  assert.equal(importSiteParam(''), undefined);
  assert.equal(importSiteParam('intl'), 'intl');
  assert.equal(importSiteParam('mars'), undefined);
  assert.equal(importSiteParam('workbuddy'), 'workbuddy');
  const pane = readFileSync('src/components/workbuddy/ImportPane.vue', 'utf8');
  assert.match(pane, /const site = ref<ImportSiteChoice>\('auto'\)/, 'the import site defaults to automatic');
  assert.match(pane, /<el-option value="auto" :label="t\('自动识别'\)" \/>/);
  const panel = readFileSync('src/components/workbuddy/useWorkBuddy.ts', 'utf8');
  // 发送：分好的批逐批交给 client.accountImport，站点参数照旧只在选了站点时才带
  assert.match(panel, /client\.accountImport\(text, siteParam\)/);
  assert.match(panel, /runImport\(\s*batches,[\s\S]*importSiteParam\(site\)/);
});

test('real plugin: the commands the plugin lets the panel call are exactly the ones the console client sends', () => {
  const declared = fixture('plugin-settings.json');
  // 没有设置页：不写 title / group / view，宿主就不会把它列进「系统设置」，rpc 白名单照常可用
  for (const key of ['title', 'group', 'view', 'hint']) assert.ok(!(key in declared), key);
  assert.deepEqual(declared.fields, []);
  assert.deepEqual(declared.rpc.read, ['panel.state']);
  const source = readFileSync('src/api/workbuddy.ts', 'utf8');
  const used = new Set([...source.matchAll(/call(?:<[^>]*>)?\('([a-z.]+)'/g)].map((match) => match[1]));
  assert.deepEqual([...used].sort(), [...declared.rpc.read, ...declared.rpc.write].sort());
});

test('real plugin: the client hands every real reply through, success or failure, and rejects what is not an answer', async () => {
  const api = await loadClient();
  const replies = fixture('replies.json');
  const state = fixture('state.json');
  const calls = [
    ['panelState', () => api.workbuddyClient().panelState(), state],
    ['loginStart', () => api.workbuddyClient().loginStart('cn'), replies['login.start.cn']],
    ['loginCheck', () => api.workbuddyClient().loginCheck('x'), replies['login.check.done']],
    ['loginCancel', () => api.workbuddyClient().loginCancel('x'), replies['login.cancel']],
    ['accountImport', () => api.workbuddyClient().accountImport('{}'), replies['import.mixed']],
    ['accountRefresh', () => api.workbuddyClient().accountRefresh('x'), replies['account.refresh.ok']],
    ['accountCheck', () => api.workbuddyClient().accountCheck('x'), replies['account.check.ok']],
    ['accountRegister', () => api.workbuddyClient().accountRegister('x'), replies['account.register.ok']],
    ['accountRemove', () => api.workbuddyClient().accountRemove('x', true), replies['account.remove.keephost']],
    ['modelsSync', () => api.workbuddyClient().modelsSync(true), replies['models.sync.force']],
    ['settingsSave', () => api.workbuddyClient().settingsSave(DEFAULT_SETTINGS), replies['settings.save.defaults']],
  ];
  for (const [label, call, reply] of calls) {
    globalThis.__rpc = async () => reply;
    const result = await call();
    assert.deepEqual(result, reply, label);
    assert.equal(api.isFailure(result), false, label);
  }
  for (const [name, reply] of Object.entries(replies).filter(([, value]) => value.ok === false)) {
    globalThis.__rpc = async () => reply;
    const result = await api.workbuddyClient().panelState();
    assert.equal(api.isFailure(result), true, name);
    assert.equal(result.message, reply.message);
  }
});

/* ---------- 守卫：令牌与链接的处理方式 ---------- */

function sourcesOf(...dirs) {
  const files = [];
  for (const dir of dirs) {
    if (!existsSync(dir)) continue;
    for (const entry of readdirSync(dir, { recursive: true })) {
      if (/\.(vue|ts)$/.test(entry)) files.push(path.join(dir, entry));
    }
  }
  return files;
}

test('the panel never renders markup from the plugin, logs, or keeps anything in browser storage', () => {
  const files = [
    ...sourcesOf('src/components/workbuddy'),
    'src/api/workbuddy.ts',
  ];
  assert.ok(files.length >= 14, `the panel files: ${files.length}`);
  for (const file of files) {
    const source = readFileSync(file, 'utf8');
    assert.ok(!/v-html|innerHTML|outerHTML|insertAdjacentHTML|document\.write|\beval\s*\(|new Function\s*\(/.test(source), `${file} renders or runs plugin text as code`);
    assert.ok(!/\bconsole\s*\./.test(source), `${file} logs`);
    assert.ok(!/localStorage|sessionStorage|indexedDB|document\.cookie/.test(source), `${file} stores something in the browser`);
  }
});

test('no Chinese or full-width punctuation is hard-coded outside t() in the panel, so the English UI has none', async () => {
  const { parse } = await import('@vue/compiler-sfc');
  const text = /[\p{Script=Han}\u3000-\u303F\uFF00-\uFFEF]/u;
  const files = [
    ...sourcesOf('src/components/workbuddy'),
    'src/api/workbuddy.ts',
  ];
  const offenders = [];
  for (const file of files) {
    let source = readFileSync(file, 'utf8');
    if (file.endsWith('.vue')) {
      const { descriptor } = parse(source);
      source = `${descriptor.scriptSetup?.content ?? ''}\n${descriptor.template?.content ?? ''}`;
    }
    const code = source
      .replace(/\bt\(\s*'(?:[^'\\]|\\.)*'/g, "t('')")
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/^\s*\/\/.*$/gm, '')
      .replace(/<!--[\s\S]*?-->/g, '');
    code.split('\n').forEach((line, index) => {
      // 行尾写了 `// plugin-text` 的行是在引用插件自己写的中文（比如同步说明里的固定写法），不是界面文字
      if (text.test(line) && !line.includes('// plugin-text')) offenders.push(`${file}:${index + 1}: ${line.trim().slice(0, 100)}`);
    });
  }
  assert.deepEqual(offenders, []);
});

test('every link that opens a new tab says it does not hand over the opener or the referrer', () => {
  let seen = 0;
  for (const file of sourcesOf('src/components/workbuddy')) {
    const source = readFileSync(file, 'utf8');
    for (const tag of source.matchAll(/<(?:a|el-button)\b[^>]*\btarget="_blank"[^>]*>/gs)) {
      seen += 1;
      assert.match(tag[0], /rel="noopener noreferrer"/, `${file}: ${tag[0]}`);
      assert.match(tag[0], /:href="link"/, `${file} links only through authLink: ${tag[0]}`);
    }
  }
  assert.ok(seen >= 2, 'the authorization link and the open button');
  const login = readFileSync('src/components/workbuddy/LoginPane.vue', 'utf8');
  assert.match(login, /const link = computed\(\(\) => authLink\(/, 'the href comes from authLink');
});

test('WorkBuddy has no settings page of its own: its features sit in the account management and the model management', () => {
  // 设置页的注册表里没有它；它的 settings.json 不写 title（宿主不会把它列进「系统设置」），只留 rpc 白名单
  const registry = readFileSync('src/views/settings/plugin-panels/index.ts', 'utf8');
  assert.ok(!/workbuddy/i.test(registry), 'no settings panel is registered for it');
  assert.ok(!existsSync('src/views/settings/plugin-panels/WorkBuddyPanel.vue'));

  // 账号管理：新建账号里的登录、批量导入里的导入、表格里的状态与积分、行内操作、连带删除、顶部的提示
  const accounts = readFileSync('src/views/accounts/AccountListView.vue', 'utf8');
  for (const piece of [
    "createWorkBuddyPanel('workbuddy'",
    'provideWorkBuddyPanel(',
    '<WorkBuddyNotices',
    '<WorkBuddyQuotaCell',
    '<WorkBuddyStatusNote',
    '<WorkBuddyRowNote',
    'command="wb-refresh"',
    'command="wb-check"',
    'command="wb-register"',
    'command="wb-relogin"',
    'workbuddy.removeAccount(',
  ]) {
    assert.ok(accounts.includes(piece), piece);
  }
  assert.match(readFileSync('src/views/accounts/components/AccountFormDialog.vue', 'utf8'), /<LoginPane \/>/);
  assert.match(readFileSync('src/views/accounts/components/account-form/AccountTypeSection.vue', 'utf8'), /workbuddy\?\.phase\.value === 'ready'/);
  assert.match(readFileSync('src/views/accounts/components/ImportDialog.vue', 'utf8'), /<ImportPane v-if="importKind === 'workbuddy'"/);

  // 模型管理：选中 WorkBuddy 厂商时出现「同步与设置」，打开抽屉
  const models = readFileSync('src/views/settings/ModelCatalogSettingsView.vue', 'utf8');
  assert.match(models, /vendorFilter\.value === workbuddy\.state\.value\.vendor\.name/);
  assert.match(models, /<WorkBuddyDrawer v-model:visible="workbuddyDrawer" \/>/);

  // 这些组件在没有 WorkBuddy 插件的部署里不出现：探测用静默请求，读不到状态就什么都不显示
  assert.match(readFileSync('src/api/workbuddy.ts', 'utf8'), /silent\?: boolean/);
  assert.match(readFileSync('src/components/workbuddy/useWorkBuddy.ts', 'utf8'), /client\.panelState\(\{ silent: true \}\)/);
});

// ---------- 账号管理、模型管理共用的面板逻辑（useWorkBuddy），对着一个假的插件跑 ----------

/** useWorkBuddy 在内存里打包：和插件通信、提示框、代理通道接口换成桩，Vue 用真的 */
async function loadPanel() {
  const stubs = {
    '@/api/plugins': `export const pluginsApi = { moduleRpc: async (id, command, payload) => globalThis.__rpc(id, command, payload) };`,
    '@/utils/http': `export class ApiError extends Error { constructor(code, message, status, data) { super(message); this.code = code; this.status = status; this.data = data; } }`,
    '@/api/proxyChannels': `export const proxyChannelsApi = { catalog: async () => ({ channels: [] }) };`,
    'element-plus': `const push = (kind) => (message) => { globalThis.__toasts.push([kind, String(message)]); };
export const ElMessage = { success: push('success'), error: push('error'), warning: push('warning'), info: push('info') };
export const ElMessageBox = { confirm: async () => undefined };`,
  };
  const result = await build({
    stdin: {
      contents: `export * from './src/components/workbuddy/useWorkBuddy'; export { ApiError } from '@/utils/http'; export { setLocale } from './src/i18n';`,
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
        name: 'stubs',
        setup(b) {
          for (const id of Object.keys(stubs)) {
            const filter = new RegExp(`^${id.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`);
            b.onResolve({ filter }, () => ({ path: id, namespace: 'stub' }));
          }
          b.onLoad({ filter: /.*/, namespace: 'stub' }, (args) => ({ contents: stubs[args.path], loader: 'js' }));
        },
      },
    ],
  });
  return import(`data:text/javascript;base64,${Buffer.from(result.outputFiles[0].text).toString('base64')}`);
}

/** 假的插件：状态、登录和账号操作的回答都可以在测试里改 */
function panelServer(lib) {
  globalThis.__toasts = [];
  const server = {
    available: true,
    accounts: [],
    logins: [],
    startReply: null,
    reply: { ok: true },
    removeReply: { ok: true },
    gate: null,
    calls: [],
  };
  globalThis.__rpc = async (_id, command) => {
    server.calls.push(command);
    if (!server.available) throw new lib.ApiError('PLUGIN_SETTINGS_UNAVAILABLE', 'plugin is not running', 404);
    switch (command) {
      case 'panel.state':
        return { ok: true, accounts: server.accounts, logins: server.logins };
      case 'login.start':
        return { ok: true, login: server.startReply };
      case 'account.remove':
        if (server.gate) await server.gate;
        return server.removeReply;
      case 'account.refresh':
      case 'account.check':
      case 'account.register':
        return server.reply;
      default:
        return { ok: true };
    }
  };
  return server;
}

const flush = async () => {
  for (let i = 0; i < 6; i += 1) await new Promise((resolve) => setTimeout(resolve, 0));
};

function wireLogin(overrides = {}) {
  return {
    loginId: 'L1',
    site: 'cn',
    status: 'pending',
    authUrl: 'https://auth.example/login',
    startedAt: at(-MINUTE),
    expiresAt: at(4 * MINUTE),
    message: '',
    ...overrides,
  };
}

test('a login that ended never comes back as waiting, even after the plugin has forgotten it', async () => {
  const lib = await loadPanel();
  const server = panelServer(lib);
  const panel = lib.createWorkBuddyPanel('workbuddy', { idlePolling: false });
  try {
    panel.start();
    await flush();
    assert.equal(panel.phase.value, 'ready');

    server.startReply = wireLogin({ loginId: 'L1' });
    assert.equal(await panel.startLogin('cn'), true);
    assert.equal(panel.dialog.loginId, 'L1');
    assert.equal(panel.hasPending.value, true);

    // 登录失败了：插件的状态里是结束后的样子，对话框显示的也是它
    server.logins = [wireLogin({ loginId: 'L1', status: 'failed', message: '授权被拒绝' })];
    await panel.load();
    assert.equal(panel.trackedLogin.value.status, 'failed');
    assert.equal(panel.hasPending.value, false);

    // 过一阵插件把结束的登录清掉了：对话框留着的不能是 login.start 时拿到的那份「等待授权」
    server.logins = [];
    await panel.load();
    assert.equal(panel.trackedLogin.value.status, 'failed', 'the dialog keeps showing how the login ended');
    assert.equal(panel.trackedLogin.value.message, '授权被拒绝');
    assert.equal(panel.hasPending.value, false, 'nothing is polled for a login that is over');

    // 结束后的样子从来没读到过，登录就没了（比如页面在后台、错过了）：当作已经结束
    server.startReply = wireLogin({ loginId: 'L2', authUrl: 'https://auth.example/second' });
    assert.equal(await panel.startLogin('cn'), true);
    assert.equal(panel.hasPending.value, true);
    server.logins = [];
    await panel.load();
    assert.equal(panel.trackedLogin.value.status, 'expired');
    assert.equal(panel.hasPending.value, false);
  } finally {
    panel.stop();
  }
});

test('a finished login only closes the sign-in form while the form is showing it', async () => {
  const lib = await loadPanel();
  const server = panelServer(lib);
  const events = { accounts: 0, done: 0 };
  const panel = lib.createWorkBuddyPanel('workbuddy', {
    idlePolling: false,
    onAccountsChanged: () => (events.accounts += 1),
    onTrackedLoginDone: () => (events.done += 1),
  });
  try {
    panel.start();
    await flush();

    // 登录还在等授权，可是表单已经关了（或者换成了编辑账号 / 别的类型）：登录完成时不能去关页面上别的表单
    server.startReply = wireLogin({ loginId: 'L1' });
    await panel.startLogin('cn');
    assert.equal(panel.dialog.visible, false);
    server.accounts = [wireAccount({ accountId: 'wb-9', uid: '9', nickname: '新号' })];
    server.logins = [wireLogin({ loginId: 'L1', status: 'done', accountId: 'wb-9' })];
    await panel.load();
    await flush();
    assert.equal(events.accounts, 1, 'the new account is in the table');
    assert.equal(events.done, 0, 'the form that is open for something else stays open');
    assert.equal(panel.dialog.loginId, '', 'the finished login is no longer tracked');
    assert.ok(globalThis.__toasts.some(([kind, text]) => kind === 'success' && text.includes('新号')));

    // 对话框正显示这次登录：完成时让页面把它收起来
    panel.openAdd();
    server.startReply = wireLogin({ loginId: 'L2' });
    await panel.startLogin('cn');
    assert.equal(panel.dialog.visible, true);
    assert.equal(panel.detached.value.length, 0, 'the login shown in the dialog is not listed again above the table');
    server.logins = [wireLogin({ loginId: 'L2', status: 'done', accountId: 'wb-9' })];
    await panel.load();
    await flush();
    assert.equal(events.done, 1);
    assert.equal(panel.dialog.visible, false);
    assert.equal(events.accounts, 2);
  } finally {
    panel.stop();
  }
});

test('a login that failed is explained in the dialog when it is open and by a message when it is not', async () => {
  const lib = await loadPanel();
  const server = panelServer(lib);
  const panel = lib.createWorkBuddyPanel('workbuddy', { idlePolling: false });
  try {
    panel.start();
    await flush();

    // 对话框关着（关了表单、登录还在等）：失败要提示，否则没人知道
    server.startReply = wireLogin({ loginId: 'L1' });
    await panel.startLogin('cn');
    server.logins = [wireLogin({ loginId: 'L1', status: 'failed', message: '授权被拒绝' })];
    await panel.load();
    await flush();
    assert.deepEqual(globalThis.__toasts.filter(([kind]) => kind === 'warning'), [['warning', '授权被拒绝']]);

    // 对话框开着：原因就写在里面，不再弹一遍
    globalThis.__toasts.length = 0;
    panel.closeAdd(true);
    panel.openAdd();
    server.startReply = wireLogin({ loginId: 'L2' });
    await panel.startLogin('cn');
    server.logins = [wireLogin({ loginId: 'L2', status: 'failed', message: '授权被拒绝' })];
    await panel.load();
    await flush();
    assert.equal(globalThis.__toasts.length, 0);
    assert.equal(panel.trackedLogin.value.message, '授权被拒绝');

    // 「继续」打开的对话框关掉之后不能一直算作开着：之后别的登录失败了照样要提示
    panel.closeAdd();
    assert.equal(panel.dialog.visible, false);
  } finally {
    panel.stop();
  }
});

test('the page rereads its accounts after the operations that can change the host, and not once it has left', async () => {
  const lib = await loadPanel();
  const server = panelServer(lib);
  let rereads = 0;
  const panel = lib.createWorkBuddyPanel('workbuddy', { idlePolling: false, onAccountsChanged: () => (rereads += 1) });
  try {
    server.accounts = [wireAccount()];
    panel.start();
    await flush();
    const account = panel.accounts.value[0];

    await panel.refreshAccount(account);
    assert.equal(rereads, 1, 'a refresh can lift a suspension the host put on the account');
    await panel.checkAccount(account);
    assert.equal(rereads, 2);
    await panel.registerAccount(account);
    assert.equal(rereads, 3, 'the host has a new account');

    // 失败的刷新什么也没改；失败的移除可能已经删掉了宿主里的账号，也要重读
    server.reply = { ok: false, code: 'upstream', message: '刷新失败' };
    assert.equal(await panel.refreshAccount(account), false);
    assert.equal(rereads, 3);
    server.removeReply = { ok: false, code: 'host', message: '凭证文件没删掉' };
    assert.equal(await panel.removeAccount(account), false);
    assert.equal(rereads, 4);
    server.removeReply = { ok: true };
    assert.equal(await panel.removeAccount(account), true);
    assert.equal(rereads, 5);

    // 页面离开时还有一个移除在途中：它收尾时不能再让（已经卸掉的）页面去读账号、弹提示
    let release;
    server.gate = new Promise((resolve) => (release = resolve));
    const inFlight = panel.removeAccount(account);
    await flush();
    panel.stop();
    release();
    await inFlight;
    assert.equal(rereads, 5);
  } finally {
    panel.stop();
  }
});

test('a plugin that was not there on the first read is probed again, and a panel that is ready is left alone', async () => {
  const lib = await loadPanel();
  const server = panelServer(lib);
  const panel = lib.createWorkBuddyPanel('workbuddy', { idlePolling: false });
  try {
    server.available = false;
    panel.start();
    await flush();
    assert.equal(panel.phase.value, 'unavailable');
    assert.equal(globalThis.__toasts.length, 0, 'the probe never complains');

    await panel.probe();
    assert.equal(panel.phase.value, 'unavailable', 'still not there');

    server.available = true;
    await panel.probe();
    assert.equal(panel.phase.value, 'ready');

    const before = server.calls.length;
    await panel.probe();
    assert.equal(server.calls.length, before, 'nothing is asked once the state has been read');
  } finally {
    panel.stop();
  }
});

test('the account form, the import dialog and the notices keep what the panel promises', () => {
  const form = readFileSync('src/views/accounts/components/AccountFormDialog.vue', 'utf8');
  // 登录页显示着才告诉面板「对话框开着」，表单关了或换了类型就收起
  assert.match(form, /props\.visible && isWorkBuddyLogin\.value/);
  assert.match(form, /workbuddy\?\.openAdd\(\)/);
  assert.match(form, /workbuddy\?\.closeAdd\(\)/);
  // 插件提供的账号（Base URL 是 plugin://…）也能编辑：地址原样保留，凭证区块换成一句说明，厂商不能改
  assert.match(form, /isPluginAccount\.value && text === /);
  assert.match(form, /<FormSection v-if="isPluginAccount"/);
  assert.match(form, /v-else-if="!isWorkBuddyLogin"/);
  assert.match(readFileSync('src/views/accounts/components/account-form/AccountBasicSection.vue', 'utf8'), /:disabled="pluginServed"/);

  // 批量导入：每次打开从头开始，关掉后马上清掉粘贴的凭证和选好的文件
  const importDialog = readFileSync('src/views/accounts/components/ImportDialog.vue', 'utf8');
  assert.match(importDialog, /@closed="resetState"/);
  assert.match(importDialog, /watch\(\s*\(\) => props\.visible/);

  // 顶部提示里的「移除凭证」和账号表里的「删除」一样先确认；列不全时说一声
  const notices = readFileSync('src/components/workbuddy/WorkBuddyNotices.vue', 'utf8');
  assert.match(notices, /ElMessageBox\.confirm\(/);
  assert.match(notices, /accountsNotice\(/);
  assert.match(notices, /panel\.detached\.value/);

  // 账号管理：按「厂商名 + Base URL」认 WorkBuddy 的账号，不要求插件的状态里有这一行（状态里最多列 100 个）
  const page = readFileSync('src/views/accounts/AccountListView.vue', 'utf8');
  assert.match(page, /if \(isWorkBuddyAccount\(row\)\)/);
  assert.ok(!/loadAccounts\(false\)/.test(page), 'a reload that skips the quota reload leaves the Codex quota cells spinning');
  assert.match(page, /workbuddy\.probe\(\)/);
  assert.match(page, /workbuddy\.dialog\.site = account\.site/);
});

test('a WorkBuddy account file is recognised by its own shape, never by the shape other vendors share', () => {
  const manager = (uid, extra = {}) => ({
    account: { uid, enterpriseId: '', nickname: '小明' },
    auth: { accessToken: 'a.b.c', refreshToken: 'r', expiresAt: 1790000000, domain: 'www.codebuddy.cn', realm: 'cn' },
    ...extra,
  });
  // 一个文件一个账号（Manager 导出的样子，文件名 workbuddy-<uid>.json）、对象数组、accounts 外壳
  assert.equal(looksLikeWorkBuddyAccounts(manager('0ddea633-ef3e-423a-a804-9631ae71b297')), true);
  assert.equal(looksLikeWorkBuddyAccounts([manager('1'), manager('2')]), true);
  assert.equal(looksLikeWorkBuddyAccounts({ accounts: [manager('1')] }), true);
  // 带着 device_token、proxy、weight 这些多余的字段也一样；auth 里写 access_token、没有 account 但有 realm / domain 的也认
  assert.equal(looksLikeWorkBuddyAccounts(manager('1', { device_token: 'x', proxy: 'p', weight: 3 })), true);
  assert.equal(looksLikeWorkBuddyAccounts({ auth: { access_token: 'tok', realm: 'global' } }), true);
  assert.equal(looksLikeWorkBuddyAccounts({ auth: { accessToken: 'tok', domain: 'www.codebuddy.ai' } }), true);
  // 身份（uid / uin / userId / user_id，插件读的那几个键）写在最外层或 auth 里也算
  assert.equal(looksLikeWorkBuddyAccounts({ uid: '42', auth: { accessToken: 'tok', refreshToken: 'r' } }), true);
  assert.equal(looksLikeWorkBuddyAccounts({ auth: { access_token: 'tok', user_id: '42' } }), true);

  // 别家的写法：令牌在最外层（Kiro、Codex、各种 API Key）。认错了就会把别家的令牌当成 WorkBuddy 的交给插件，所以一概不认
  assert.equal(looksLikeWorkBuddyAccounts({ accessToken: 'a', refreshToken: 'r', clientId: 'c' }), false);
  assert.equal(looksLikeWorkBuddyAccounts({ type: 'codex', access_token: 'a', refresh_token: 'r', id_token: 'i' }), false);
  assert.equal(looksLikeWorkBuddyAccounts({ credentials: { accessToken: 'a' } }), false);
  assert.equal(looksLikeWorkBuddyAccounts([{ provider: 'openai', apiKey: 'sk-1' }]), false);
  // 令牌放在 auth 里但没有任何 WorkBuddy 的标记，也不认；令牌是空的、不是字符串、auth 不是对象的同样不认
  assert.equal(looksLikeWorkBuddyAccounts({ auth: { accessToken: 'tok' } }), false);
  assert.equal(looksLikeWorkBuddyAccounts(manager('1', { auth: { accessToken: '  ', realm: 'cn' } })), false);
  assert.equal(looksLikeWorkBuddyAccounts({ account: { uid: '1' }, auth: 'tok' }), false);
  assert.equal(looksLikeWorkBuddyAccounts({ account: { uid: '1' }, auth: { accessToken: 5, realm: 'cn' } }), false);
  // 一批里混着别家的：整批不算（谁该转走由调用方一个个文件判断，这里只回答「是不是全都是」）
  assert.equal(looksLikeWorkBuddyAccounts([manager('1'), { accessToken: 'a' }]), false);
  // 空的、不是对象的：不认，也不抛
  for (const value of [null, undefined, 5, 'text', [], {}, { accounts: [] }]) {
    assert.equal(looksLikeWorkBuddyAccounts(value), false);
  }
});

test('only the files WorkBuddy Manager itself makes are sent to the WorkBuddy import by their name', () => {
  for (const name of ['accounts.zip', 'ACCOUNTS.ZIP', 'workbuddy-1.json.disabled', 'x.JSON.DISABLED']) {
    assert.equal(isManagerFileName(name), true, name);
  }
  for (const name of ['workbuddy-1.json', 'accounts.json', 'zip', 'a.zip.json', 'notes.txt', '']) {
    assert.equal(isManagerFileName(name), false, name);
  }
});

test('the bulk import dialog hands WorkBuddy files and pasted accounts over to the WorkBuddy import instead of rejecting them', () => {
  const dialog = readFileSync('src/views/accounts/components/ImportDialog.vue', 'utf8');
  assert.match(dialog, /looksLikeWorkBuddyAccounts\(payload\)/, 'every chosen or dropped file is looked at');
  assert.match(dialog, /looksLikeWorkBuddyAccounts\(parsed\)/, 'so is the pasted text');
  assert.match(dialog, /pane\.addFiles\(files\)/);
  assert.match(dialog, /pane\.addText\(pasted\)/);
  assert.match(dialog, /ref="workbuddyPane"/);
  // 没有 WorkBuddy 插件在运行时说明原因，而不是报「不是可识别的账号导入 JSON」
  assert.match(dialog, /rejectWithoutWorkBuddy\(label\)/);
  assert.match(readFileSync('src/components/workbuddy/ImportPane.vue', 'utf8'), /defineExpose\(/);
});
