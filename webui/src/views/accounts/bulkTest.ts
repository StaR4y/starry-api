/**
 * 一键测试所有账号的纯逻辑：选范围、按并发数一个一个排队测、可以中途停止、把结果汇总成和后台批量测试一样的结构。
 * 不碰界面，也不发请求：怎么测一个账号由调用方给（run），这里只管排队和统计。
 *
 * 为什么在前端逐个账号测，而不是一次把整批交给后台的批量测试接口：整批要等所有账号都测完才有回答，
 * 没有进度、不能中途停，账号一多还会撞上请求超时；逐个测则每个账号的结果马上就能显示，停止也立刻生效。
 */
import type { Account, TestAccountItem, TestAccountsResult } from '@/types/api';

/** 同时最多测几个账号：后台一次批量测试的并发上限是 16，这里留一半，免得一次把上游的限流打满 */
export const BULK_TEST_MAX_CONCURRENCY = 8;
export const BULK_TEST_DEFAULT_CONCURRENCY = 3;

/** 测哪些账号：全部 / 当前筛选出来的 / 表格里勾选的 */
export type BulkTestScope = 'all' | 'filtered' | 'selected';

/**
 * 并发数落在 1 到上限之间；不是数字（输入框清空后是 null / undefined / 空串）就用默认值。
 * 注意 Number(null) 是 0，不能直接转：那会被夹成 1，而不是默认值。
 */
export function clampConcurrency(value: unknown): number {
  const numeric = typeof value === 'number' || (typeof value === 'string' && value.trim() !== '');
  if (!numeric) return BULK_TEST_DEFAULT_CONCURRENCY;
  const number = Math.floor(Number(value));
  if (!Number.isFinite(number)) return BULK_TEST_DEFAULT_CONCURRENCY;
  return Math.min(BULK_TEST_MAX_CONCURRENCY, Math.max(1, number));
}

/** 按范围取出要测的账号：同一个账号 ID 只测一次，保持列表里的顺序 */
export function pickScope(
  scope: BulkTestScope,
  lists: { all: readonly Account[]; filtered: readonly Account[]; selected: readonly Account[] },
): Account[] {
  const list = scope === 'selected' ? lists.selected : scope === 'filtered' ? lists.filtered : lists.all;
  const seen = new Set<string>();
  const picked: Account[] = [];
  for (const account of list) {
    if (seen.has(account.accountId)) continue;
    seen.add(account.accountId);
    picked.push(account);
  }
  return picked;
}

export type InactiveKind = 'disabled' | 'suspended' | 'exhausted';

/**
 * 账号现在不能用的原因（和账号表里「正常运行」的判断一样）：已停用、被挂起、额度用完；能用就是 null。
 * 后台的「只测可用账号」在勾了「测试后更新账号状态」时不跳过它们，所以一键测试在前端自己判断，
 * 说「默认跳过」就真的不测、也不会动它们。
 */
export function inactiveKind(account: Account): InactiveKind | null {
  if (!account.enabled) return 'disabled';
  if (account.suspendedAt) return 'suspended';
  if (account.quotaExhaustedAt) return 'exhausted';
  return null;
}

/** 没有去测的账号：结果里标为「跳过」，说明原因 */
export function skippedItem(account: Account, reason: string): TestAccountItem {
  return {
    accountId: account.accountId,
    email: account.email ?? null,
    status: 'SKIPPED',
    message: reason,
    detail: reason,
    statusCode: null,
    latencyMs: null,
    testedAt: new Date().toISOString(),
    model: null,
  };
}

/** 请求本身失败了（网络、超时、后台报错）：记成这个账号测试失败，不让一个账号的失败拖垮整批 */
export function failedItem(account: Account, error: unknown, model: string | null = null): TestAccountItem {
  const message = (error instanceof Error ? error.message : String(error)).trim() || 'Request failed';
  const status = (error as { status?: unknown } | null)?.status;
  return {
    accountId: account.accountId,
    email: account.email ?? null,
    status: 'FAILED',
    message: message.length > 200 ? `${message.slice(0, 200)}…` : message,
    detail: message,
    statusCode: typeof status === 'number' ? status : null,
    latencyMs: null,
    testedAt: new Date().toISOString(),
    model,
  };
}

export interface BulkTestHooks {
  /** 同时测几个 */
  concurrency: number;
  /** 返回 true 后不再开始新的测试；已经在测的等它们结束 */
  cancelled(): boolean;
  /** 测一个账号，返回它的结果。抛出的错误在这里变成「失败」 */
  run(account: Account): Promise<TestAccountItem>;
  started?(account: Account): void;
  finished?(account: Account, item: TestAccountItem): void;
}

export interface BulkTestRun {
  /** 测过的账号的结果，按账号在列表里的顺序（没测的不在里面） */
  items: TestAccountItem[];
  /** 中途停止了、还有账号没测 */
  stopped: boolean;
  /** 因为停止而没测的账号数 */
  notRun: number;
}

/** 按并发数把账号一个个测完（或测到被停止）。永远不会抛出：每个账号的失败都记在它自己的结果里 */
export async function runBulkTest(
  accounts: readonly Account[],
  hooks: BulkTestHooks,
): Promise<BulkTestRun> {
  const results: Array<TestAccountItem | undefined> = new Array(accounts.length);
  let next = 0;

  async function worker(): Promise<void> {
    while (!hooks.cancelled()) {
      const index = next;
      next += 1;
      if (index >= accounts.length) return;
      const account = accounts[index];
      hooks.started?.(account);
      let item: TestAccountItem;
      try {
        item = await hooks.run(account);
      } catch (error) {
        item = failedItem(account, error);
      }
      results[index] = item;
      hooks.finished?.(account, item);
    }
  }

  const workers = Math.min(clampConcurrency(hooks.concurrency), accounts.length);
  await Promise.all(Array.from({ length: workers }, () => worker()));

  const items = results.filter((item): item is TestAccountItem => item !== undefined);
  const notRun = accounts.length - items.length;
  return { items, stopped: notRun > 0, notRun };
}

/** 汇总成后台批量测试返回的结构，直接交给「批量账号测试结果」对话框 */
export function summarizeBulkTest(
  items: readonly TestAccountItem[],
  startedAt: Date,
  finishedAt: Date,
): TestAccountsResult {
  const count = (status: TestAccountItem['status']) =>
    items.filter((item) => item.status === status).length;
  return {
    total: items.length,
    success: count('SUCCESS'),
    failed: count('FAILED'),
    skipped: count('SKIPPED'),
    startedAt: startedAt.toISOString(),
    finishedAt: finishedAt.toISOString(),
    items: [...items],
  };
}
