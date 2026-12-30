import assert from 'node:assert/strict';
import path from 'node:path';
import { test } from 'node:test';
import { build } from 'esbuild';

// 一键测试的纯逻辑在内存里打包（只有类型引用 @/types/api，打包时会被抹掉）。
const compiled = await build({
  stdin: {
    contents: `export * from './src/views/accounts/bulkTest';`,
    resolveDir: process.cwd(),
    loader: 'ts',
  },
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  alias: { '@': path.resolve('src') },
});
const lib = await import(
  `data:text/javascript;base64,${Buffer.from(compiled.outputFiles[0].text).toString('base64')}`
);
const {
  BULK_TEST_DEFAULT_CONCURRENCY,
  BULK_TEST_MAX_CONCURRENCY,
  clampConcurrency,
  pickScope,
  inactiveKind,
  skippedItem,
  failedItem,
  runBulkTest,
  summarizeBulkTest,
} = lib;

const account = (id, extra = {}) => ({ accountId: id, email: `${id}@example.test`, enabled: true, ...extra });
const accounts = (count) => Array.from({ length: count }, (_, i) => account(`a${i + 1}`));
const pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const okItem = (a) => ({
  accountId: a.accountId,
  email: a.email ?? null,
  status: 'SUCCESS',
  message: 'OK',
  detail: 'OK',
  statusCode: 200,
  latencyMs: 12,
  testedAt: '2026-11-12T00:00:00.000Z',
  model: 'auto',
});

test('the number of accounts tested at once stays between one and the limit, and a bad value falls back to the default', () => {
  assert.equal(BULK_TEST_DEFAULT_CONCURRENCY, 3);
  assert.equal(BULK_TEST_MAX_CONCURRENCY, 8);
  assert.equal(clampConcurrency(3), 3);
  assert.equal(clampConcurrency(3.9), 3);
  assert.equal(clampConcurrency('5'), 5);
  assert.equal(clampConcurrency(0), 1);
  assert.equal(clampConcurrency(-4), 1);
  assert.equal(clampConcurrency(100), 8);
  // 输入框清空后 el-input-number 给的是 null / undefined（Number(null) 是 0，不能直接转，否则会变成 1）
  for (const bad of [undefined, null, NaN, 'many', '', '   ', {}, [], false, Infinity]) {
    assert.equal(clampConcurrency(bad), 3, String(bad));
  }
});

test('the scope picks its own list, tests an account ID once, and keeps the order of the list', () => {
  const all = [account('a'), account('b'), account('c'), account('a')];
  const filtered = [account('c'), account('b')];
  const selected = [account('b'), account('b')];
  const lists = { all, filtered, selected };
  assert.deepEqual(pickScope('all', lists).map((a) => a.accountId), ['a', 'b', 'c']);
  assert.deepEqual(pickScope('filtered', lists).map((a) => a.accountId), ['c', 'b']);
  assert.deepEqual(pickScope('selected', lists).map((a) => a.accountId), ['b']);
  assert.deepEqual(pickScope('selected', { all, filtered, selected: [] }), []);
});

test('an account is inactive when it is disabled, suspended or out of quota, and a usable one is not', () => {
  assert.equal(inactiveKind(account('x')), null);
  assert.equal(inactiveKind(account('x', { enabled: false })), 'disabled');
  assert.equal(inactiveKind(account('x', { suspendedAt: '2026-11-12T00:00:00Z' })), 'suspended');
  assert.equal(inactiveKind(account('x', { quotaExhaustedAt: '2026-11-12T00:00:00Z' })), 'exhausted');
  // 几种同时有时，先说最根本的：停用 > 挂起 > 额度用完
  assert.equal(
    inactiveKind(account('x', { enabled: false, suspendedAt: 'x', quotaExhaustedAt: 'y' })),
    'disabled',
  );
  assert.equal(inactiveKind(account('x', { suspendedAt: 'x', quotaExhaustedAt: 'y' })), 'suspended');
  assert.equal(inactiveKind(account('x', { suspendedAt: null, quotaExhaustedAt: null })), null);
});

test('a skipped account is reported as skipped with the reason and no model, status code or timing', () => {
  const item = skippedItem(account('s1'), 'The account is disabled');
  assert.equal(item.accountId, 's1');
  assert.equal(item.email, 's1@example.test');
  assert.equal(item.status, 'SKIPPED');
  assert.equal(item.message, 'The account is disabled');
  assert.equal(item.detail, 'The account is disabled');
  assert.equal(item.statusCode, null);
  assert.equal(item.latencyMs, null);
  assert.equal(item.model, null);
  assert.ok(!Number.isNaN(Date.parse(item.testedAt)));
  assert.equal(skippedItem({ accountId: 'n' }, 'r').email, null, 'an account without an email');
});

test('a request that failed becomes the failure of that account: its message, its HTTP status, a cut-down message for the table', () => {
  const error = Object.assign(new Error('timeout of 30000ms exceeded'), { status: 504 });
  const item = failedItem(account('f1'), error, 'gpt-5');
  assert.equal(item.status, 'FAILED');
  assert.equal(item.message, 'timeout of 30000ms exceeded');
  assert.equal(item.detail, 'timeout of 30000ms exceeded');
  assert.equal(item.statusCode, 504);
  assert.equal(item.model, 'gpt-5');
  assert.equal(item.latencyMs, null);

  // 太长的消息：表格里那条截断，详情里留全文
  const long = 'x'.repeat(500);
  const cut = failedItem(account('f2'), new Error(long));
  assert.equal(cut.message.length, 201);
  assert.ok(cut.message.endsWith('…'));
  assert.equal(cut.detail, long);
  // 不是 Error（被抛出来的字符串）、没有消息、状态码不是数字
  assert.equal(failedItem(account('f3'), 'boom').message, 'boom');
  assert.equal(failedItem(account('f4'), new Error('  ')).message, 'Request failed');
  assert.equal(failedItem(account('f5'), Object.assign(new Error('e'), { status: '500' })).statusCode, null);
  assert.equal(failedItem(account('f6'), null).message, 'null');
});

test('every account is tested, never more than the limit at once, and the results keep the order of the list', async () => {
  const list = accounts(10);
  let inFlight = 0;
  let peak = 0;
  const started = [];
  const finished = [];
  const run = await runBulkTest(list, {
    concurrency: 3,
    cancelled: () => false,
    // 先开始的账号反而更慢：完成的顺序和列表的顺序不一样
    run: async (a) => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await pause(a.accountId === 'a1' ? 30 : 5);
      inFlight -= 1;
      return okItem(a);
    },
    started: (a) => started.push(a.accountId),
    finished: (a) => finished.push(a.accountId),
  });
  assert.equal(peak, 3);
  assert.equal(run.stopped, false);
  assert.equal(run.notRun, 0);
  assert.deepEqual(run.items.map((item) => item.accountId), list.map((a) => a.accountId));
  assert.equal(started.length, 10);
  assert.equal(finished.length, 10);
  assert.notDeepEqual(finished, list.map((a) => a.accountId), 'the slow first account finished late');
});

test('one at a time when the limit is one, and the limit is never larger than the number of accounts', async () => {
  let inFlight = 0;
  let peak = 0;
  const one = await runBulkTest(accounts(4), {
    concurrency: 1,
    cancelled: () => false,
    run: async (a) => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await pause(3);
      inFlight -= 1;
      return okItem(a);
    },
  });
  assert.equal(peak, 1);
  assert.equal(one.items.length, 4);

  inFlight = 0;
  peak = 0;
  const few = await runBulkTest(accounts(2), {
    concurrency: 8,
    cancelled: () => false,
    run: async (a) => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await pause(3);
      inFlight -= 1;
      return okItem(a);
    },
  });
  assert.equal(peak, 2);
  assert.equal(few.items.length, 2);

  const none = await runBulkTest([], { concurrency: 3, cancelled: () => false, run: async (a) => okItem(a) });
  assert.deepEqual(none, { items: [], stopped: false, notRun: 0 });
});

test('stopping starts nothing new, lets the accounts already being tested finish, and says how many were not tested', async () => {
  const list = accounts(8);
  let stop = false;
  const started = [];
  const run = await runBulkTest(list, {
    concurrency: 2,
    cancelled: () => stop,
    run: async (a) => {
      await pause(10);
      return okItem(a);
    },
    started: (a) => {
      started.push(a.accountId);
      // 第三个账号开始时按下「停止」：它和同时在测的那个会测完，之后不再开始新的
      if (started.length === 3) stop = true;
    },
  });
  assert.equal(run.stopped, true);
  assert.equal(started.length, 3, 'only the accounts started before the stop were tested');
  assert.deepEqual(run.items.map((item) => item.accountId), ['a1', 'a2', 'a3']);
  assert.equal(run.notRun, 5);
});

test('an account whose test throws only fails itself: the others are tested and the run never throws', async () => {
  const list = accounts(5);
  const run = await runBulkTest(list, {
    concurrency: 2,
    cancelled: () => false,
    run: async (a) => {
      await pause(2);
      if (a.accountId === 'a2') throw Object.assign(new Error('Network Error'), { status: undefined });
      if (a.accountId === 'a4') throw Object.assign(new Error('Bad gateway'), { status: 502 });
      return okItem(a);
    },
  });
  assert.equal(run.items.length, 5);
  assert.deepEqual(run.items.map((item) => item.status), ['SUCCESS', 'FAILED', 'SUCCESS', 'FAILED', 'SUCCESS']);
  assert.equal(run.items[1].message, 'Network Error');
  assert.equal(run.items[1].statusCode, null);
  assert.equal(run.items[3].statusCode, 502);
  assert.equal(run.stopped, false);

  // 同步抛出的错误（run 不是 async）也一样
  const sync = await runBulkTest(accounts(2), {
    concurrency: 1,
    cancelled: () => false,
    run: (a) => {
      throw new Error(`sync ${a.accountId}`);
    },
  });
  assert.deepEqual(sync.items.map((item) => item.message), ['sync a1', 'sync a2']);
});

test('the summary counts successes, failures and skips and has the shape of the server batch result', () => {
  const items = [
    okItem(account('a')),
    { ...okItem(account('b')), status: 'FAILED' },
    { ...okItem(account('c')), status: 'SKIPPED' },
    { ...okItem(account('d')), status: 'SKIPPED' },
    okItem(account('e')),
  ];
  const started = new Date('2026-11-12T01:00:00.000Z');
  const finished = new Date('2026-11-12T01:01:12.500Z');
  const summary = summarizeBulkTest(items, started, finished);
  assert.deepEqual(
    { total: summary.total, success: summary.success, failed: summary.failed, skipped: summary.skipped },
    { total: 5, success: 2, failed: 1, skipped: 2 },
  );
  assert.equal(summary.startedAt, '2026-11-12T01:00:00.000Z');
  assert.equal(summary.finishedAt, '2026-11-12T01:01:12.500Z');
  assert.deepEqual(summary.items, items);
  assert.notEqual(summary.items, items, 'the summary has its own list');
  assert.deepEqual(Object.keys(summary).sort(), ['failed', 'finishedAt', 'items', 'skipped', 'startedAt', 'success', 'total']);
  assert.equal(summarizeBulkTest([], started, finished).total, 0);
});
