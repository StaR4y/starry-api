<script setup lang="ts">
  /**
   * 一行小指标：每格上面是名称，下面是数字，按阈值着色；有含义提示的格子悬停可看。
   * 中转和门控的最近指标都用它，不再是一串彩色标签。
   */
  export interface StripMetric {
    key: string;
    label: string;
    value: string;
    tone?: 'success' | 'warning' | 'danger' | 'info' | '';
    hint?: string;
  }

  defineProps<{ metrics: StripMetric[] }>();
</script>

<template>
  <dl class="metric-strip">
    <el-tooltip
      v-for="metric in metrics"
      :key="metric.key"
      :disabled="!metric.hint"
      :content="metric.hint"
      placement="top"
    >
      <div
        class="metric-strip__cell"
        :class="{ 'has-hint': !!metric.hint }"
        :tabindex="metric.hint ? 0 : -1"
      >
        <dt>{{ metric.label }}</dt>
        <dd :class="metric.tone ? `is-${metric.tone}` : ''">{{ metric.value }}</dd>
      </div>
    </el-tooltip>
  </dl>
</template>

<style scoped lang="scss">
  .metric-strip {
    display: flex;
    flex-wrap: wrap;
    gap: 6px 22px;
    margin: 0;

    &__cell {
      min-width: 0;

      &.has-hint {
        cursor: help;

        dt {
          text-decoration: underline dotted
            color-mix(in srgb, var(--kp-text-muted) 60%, transparent);
          text-underline-offset: 3px;
        }
      }
    }

    dt {
      font-size: 11.5px;
      color: var(--kp-text-muted);
      white-space: nowrap;
    }

    dd {
      margin: 2px 0 0;
      font-size: 14px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text);
      white-space: nowrap;

      &.is-success {
        color: var(--kp-success);
      }

      &.is-warning {
        color: var(--kp-warning);
      }

      &.is-danger {
        color: var(--kp-danger);
      }
    }
  }
</style>
