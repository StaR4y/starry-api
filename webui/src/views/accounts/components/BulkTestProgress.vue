<script setup lang="ts">
  /**
   * 「一键测试」的进度条和结果摘要，放在账号表格上方：
   * 测试进行中显示进度、成功 / 失败 / 跳过的个数和「停止」；结束后显示摘要、「查看结果」和「关闭」。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { TestAccountsResult } from '@/types/api';

  const props = defineProps<{
    running: boolean;
    /** 已经点了「停止」，在等正在测的账号测完 */
    stopping: boolean;
    total: number;
    done: number;
    success: number;
    failed: number;
    skipped: number;
    /** 因为停止而没测的账号数 */
    notRun: number;
    /** 最近一次结束的结果；进行中或已经关掉时是 null */
    result: TestAccountsResult | null;
  }>();

  const emit = defineEmits<{
    (e: 'stop'): void;
    (e: 'show-result'): void;
    (e: 'dismiss'): void;
  }>();

  const visible = computed(() => props.running || props.result !== null);
  const percent = computed(() =>
    props.total > 0 ? Math.min(100, Math.round((props.done / props.total) * 100)) : 0,
  );
  const status = computed(() => {
    if (props.running) return undefined;
    return props.failed > 0 ? 'exception' : 'success';
  });

  const title = computed(() => {
    if (props.running) {
      return props.stopping
        ? t('正在停止，等正在测的账号测完…')
        : t('正在测试账号 {p0} / {p1}', { p0: props.done, p1: props.total });
    }
    return props.notRun > 0
      ? t('已停止：测了 {p0} / {p1} 个账号', { p0: props.done, p1: props.total })
      : t('测试完成：共 {p0} 个账号', { p0: props.total });
  });

  /** 结束后的用时：不到一分钟写秒，超过写分和秒 */
  const elapsed = computed(() => {
    const result = props.result;
    if (!result) return '';
    const ms = Date.parse(result.finishedAt) - Date.parse(result.startedAt);
    if (!Number.isFinite(ms) || ms < 0) return '';
    const seconds = Math.max(1, Math.round(ms / 1000));
    const text =
      seconds < 60
        ? t('{p0} 秒', { p0: seconds })
        : t('{p0} 分 {p1} 秒', { p0: Math.floor(seconds / 60), p1: seconds % 60 });
    return t('用时 {p0}', { p0: text });
  });
</script>

<template>
  <div v-if="visible" class="bulk-test glass-panel" role="status" aria-live="polite">
    <div class="bulk-test__head">
      <strong class="bulk-test__title">{{ title }}</strong>
      <span class="bulk-test__counts">
        <span class="is-success">{{ t('成功') }} {{ success }}</span>
        <span class="is-danger">{{ t('失败') }} {{ failed }}</span>
        <span class="is-muted">{{ t('跳过') }} {{ skipped }}</span>
        <span v-if="elapsed" class="is-muted">{{ elapsed }}</span>
      </span>
      <span class="bulk-test__actions">
        <el-button v-if="running" size="small" :loading="stopping" @click="emit('stop')">
          {{ t('停止') }}
        </el-button>
        <template v-else>
          <el-button size="small" type="primary" @click="emit('show-result')">
            {{ t('查看结果') }}
          </el-button>
          <el-button size="small" @click="emit('dismiss')">{{ t('关闭') }}</el-button>
        </template>
      </span>
    </div>
    <el-progress
      :percentage="percent"
      :status="status"
      :stroke-width="6"
      :show-text="false"
      :aria-label="t('测试进度')"
    />
  </div>
</template>

<style scoped lang="scss">
  .bulk-test {
    display: grid;
    gap: 10px;
    margin-bottom: 12px;
    padding: 12px 16px;

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 16px;
    }

    &__title {
      font-size: 14px;
    }

    &__counts {
      display: flex;
      flex-wrap: wrap;
      gap: 4px 14px;
      font-size: 13px;
      font-variant-numeric: tabular-nums;

      .is-success {
        color: var(--kp-success);
      }

      .is-danger {
        color: var(--kp-danger);
      }

      .is-muted {
        color: var(--kp-text-muted);
      }
    }

    &__actions {
      display: flex;
      gap: 8px;
      margin-left: auto;
    }
  }
</style>
