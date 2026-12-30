/**
 * 「一键测试」的运行状态：进度、计数、正在测的账号、最后一次的结果，和开始 / 停止 / 关掉提示。
 * 怎么排队和统计在 bulkTest.ts（纯逻辑）；怎么测一个账号、测完一个后更新页面都由页面通过 hooks 给。
 * 页面离开时不再开始新的测试，也不再回调页面。
 */
import { onBeforeUnmount, reactive, ref } from 'vue';
import type { Account, TestAccountItem, TestAccountsResult } from '@/types/api';
import { runBulkTest, summarizeBulkTest } from './bulkTest';

export interface BulkTestRunOptions {
  /** 同时测几个账号 */
  concurrency: number;
  /** 也测试已停用、挂起、额度用尽的账号（默认跳过它们） */
  includeInactive: boolean;
  /** 测试后更新账号状态：成功的恢复可用，失败的按原因停用 */
  updateStatus: boolean;
}

export interface BulkTestHooks {
  /** 测一个账号 */
  run(account: Account, options: BulkTestRunOptions): Promise<TestAccountItem>;
  /** 一个账号测完了（页面用它更新这一行） */
  onItem(account: Account, item: TestAccountItem): void;
  /** 整批结束（测完或被停止）：页面用它刷新账号列表、提示结果 */
  onDone(result: TestAccountsResult, info: { stopped: boolean; notRun: number }): void | Promise<void>;
}

export function useBulkAccountTest(hooks: BulkTestHooks) {
  const running = ref(false);
  const stopping = ref(false);
  const total = ref(0);
  const done = ref(0);
  const success = ref(0);
  const failed = ref(0);
  const skipped = ref(0);
  /** 因为停止而没测的账号数 */
  const notRun = ref(0);
  /** 最近一次结束的结果；还没跑过、或者提示已经关掉时是 null */
  const result = ref<TestAccountsResult | null>(null);
  /** 正在测的账号 ID：表格里这些行的测试按钮显示转圈 */
  const active = reactive(new Set<string>());

  let cancelled = false;
  let disposed = false;

  function reset() {
    total.value = 0;
    done.value = 0;
    success.value = 0;
    failed.value = 0;
    skipped.value = 0;
    notRun.value = 0;
    result.value = null;
    active.clear();
  }

  async function start(accounts: readonly Account[], options: BulkTestRunOptions): Promise<void> {
    if (running.value || accounts.length === 0) return;
    reset();
    cancelled = false;
    running.value = true;
    stopping.value = false;
    total.value = accounts.length;
    const startedAt = new Date();

    const run = await runBulkTest(accounts, {
      concurrency: options.concurrency,
      cancelled: () => cancelled || disposed,
      run: (account) => hooks.run(account, options),
      started: (account) => {
        if (!disposed) active.add(account.accountId);
      },
      finished: (account, item) => {
        if (disposed) return;
        active.delete(account.accountId);
        done.value += 1;
        if (item.status === 'SUCCESS') success.value += 1;
        else if (item.status === 'FAILED') failed.value += 1;
        else skipped.value += 1;
        hooks.onItem(account, item);
      },
    });
    if (disposed) return;

    active.clear();
    notRun.value = run.notRun;
    result.value = summarizeBulkTest(run.items, startedAt, new Date());
    running.value = false;
    stopping.value = false;
    await hooks.onDone(result.value, { stopped: run.stopped, notRun: run.notRun });
  }

  /** 不再开始新的测试；已经在测的等它们测完 */
  function stop() {
    if (!running.value) return;
    cancelled = true;
    stopping.value = true;
  }

  /** 关掉结果提示（测试进行中不关） */
  function dismiss() {
    if (running.value) return;
    reset();
  }

  onBeforeUnmount(() => {
    disposed = true;
    cancelled = true;
  });

  return {
    running,
    stopping,
    total,
    done,
    success,
    failed,
    skipped,
    notRun,
    result,
    isActive: (accountId: string) => active.has(accountId),
    start,
    stop,
    dismiss,
  };
}
