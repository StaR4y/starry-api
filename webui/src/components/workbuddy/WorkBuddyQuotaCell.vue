<script setup lang="ts">
  /**
   * 账号管理里 WorkBuddy 账号的「可用配额」：插件查到的积分（剩余 / 总额）、剩余比例、什么时候查的，
   * 还没查过时给一个「查询」；点刷新让插件重新查一次（account.check，同时会重新读目录）。
   */
  import { computed } from 'vue';
  import { Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { AccountRowView } from './workbuddyMeta';

  const props = defineProps<{
    row: AccountRowView;
    /** 正在查 */
    checking: boolean;
  }>();

  const emit = defineEmits<{
    (e: 'check'): void;
  }>();

  const credits = computed(() => props.row.credits);
  const percent = computed(() =>
    credits.value && credits.value.ratio !== null ? Math.round(credits.value.ratio * 100) : null,
  );
  const meterStatus = computed(() => {
    if (!credits.value) return undefined;
    if (credits.value.tone === 'empty') return 'exception';
    return credits.value.tone === 'low' ? 'warning' : 'success';
  });
</script>

<template>
  <div class="wb-quota">
    <template v-if="credits">
      <div class="wb-quota__line">
        <strong :class="`is-${credits.tone}`">{{ credits.text }}</strong>
        <small>{{ t('积分') }}</small>
        <el-tooltip :content="t('重新查询')" placement="top">
          <el-button
            link
            size="small"
            :icon="Refresh"
            :loading="checking"
            :aria-label="t('重新查询')"
            @click.stop="emit('check')"
          />
        </el-tooltip>
      </div>
      <el-progress
        v-if="percent !== null"
        :percentage="percent"
        :status="meterStatus"
        :stroke-width="6"
        :show-text="false"
      />
      <small class="wb-quota__time" :title="credits.checkedAbsolute">{{
        t('{p0}查询', { p0: credits.checkedText })
      }}</small>
    </template>
    <el-button v-else link type="primary" size="small" :loading="checking" @click.stop="emit('check')">
      {{ t('查询积分') }}
    </el-button>
  </div>
</template>

<style scoped lang="scss">
  .wb-quota {
    display: flex;
    flex-direction: column;
    gap: 3px;
    min-width: 0;

    &__line {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 2px 6px;

      strong {
        font-size: 13px;
        font-variant-numeric: tabular-nums;

        &.is-low {
          color: var(--kp-warning);
        }

        &.is-empty {
          color: var(--kp-danger);
        }
      }

      small {
        color: var(--kp-text-muted);
        font-size: 12px;
      }

      :deep(.el-button) {
        margin-left: auto;
      }
    }

    &__time {
      color: var(--kp-text-muted);
      font-size: 11px;
    }
  }
</style>
