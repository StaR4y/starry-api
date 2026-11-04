<script setup lang="ts">
  /**
   * 厂商概览：名称、此刻是否按号池服务、主开关「启用分级」，以及几个一眼要看的数字
   * （号池数、已保存配置里的账号数、最近一段时间网关自己选号池的请求数和降级率）。
   * 开关改的是草稿；状态和数字来自已保存的配置和运行状态。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { SourceTierVendorStatus } from '@/api/sourceTiers';
  import { formatNumber } from '@/utils/format';
  import { degradedPercent, degradedTone, formatPercent, notServingReason } from './tierStatusMeta';

  const props = defineProps<{
    label: string;
    enabled: boolean;
    status: SourceTierVendorStatus | null;
    nativeTiers: boolean;
    /** 「启用」旁随状态变化的提示 */
    note?: string;
    tierCount: number;
    enabledTierCount: number;
    /** 已保存配置里各号池收下的启用账号数之和；没有保存过时为 null */
    accounts: number | null;
    windowMinutes: number;
    switchDisabled: boolean;
  }>();
  const emit = defineEmits<{ 'update:enabled': [enabled: boolean] }>();

  const live = computed(() => {
    if (!props.status) return { tone: 'idle', text: t('还没有保存的号池') };
    if (props.status.serving) return { tone: 'on', text: t('正在按号池服务') };
    return { tone: 'idle', text: notServingReason(props.status, props.nativeTiers) ?? '' };
  });
  const degraded = computed(() => (props.status ? degradedPercent(props.status) : null));
</script>

<template>
  <section class="overview surface-card">
    <div class="overview__head">
      <div class="overview__title">
        <h2>{{ label }}</h2>
        <p class="overview__live" :class="`is-${live.tone}`">
          <i />
          {{ live.text }}
        </p>
      </div>
      <div class="overview__switch">
        <span>{{ t('启用分级') }}</span>
        <el-switch
          size="large"
          :model-value="enabled"
          :disabled="switchDisabled"
          :aria-label="t('启用分级')"
          @update:model-value="emit('update:enabled', Boolean($event))"
        />
      </div>
    </div>
    <p v-if="note" class="overview__note">{{ note }}</p>

    <dl class="overview__stats">
      <div>
        <dt>{{ t('号池') }}</dt>
        <dd>
          {{ formatNumber(tierCount) }}
          <small v-if="enabledTierCount !== tierCount">
            {{ t('启用 {p0}', { p0: formatNumber(enabledTierCount) }) }}
          </small>
        </dd>
      </div>
      <div>
        <dt>{{ t('账号') }}</dt>
        <dd>{{ accounts === null ? '—' : formatNumber(accounts) }}</dd>
      </div>
      <div>
        <dt>{{ t('{p0} 分钟自动选号', { p0: windowMinutes }) }}</dt>
        <dd>{{ status ? formatNumber(status.autoServed) : '—' }}</dd>
      </div>
      <div>
        <dt>{{ t('降级率') }}</dt>
        <dd :class="`is-${degradedTone(degraded)}`">{{ formatPercent(degraded) }}</dd>
      </div>
    </dl>
  </section>
</template>

<style scoped lang="scss">
  .overview {
    container: overview / inline-size;
    padding: 18px 22px 16px;

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px 24px;
    }

    &__title {
      min-width: 0;

      h2 {
        margin: 0;
        font-size: 20px;
        font-weight: 700;
        letter-spacing: -0.01em;
        color: var(--kp-text);
      }
    }

    &__live {
      display: flex;
      align-items: center;
      gap: 8px;
      margin: 6px 0 0;
      font-size: 13px;
      color: var(--kp-text-secondary);

      i {
        flex: 0 0 auto;
        width: 8px;
        height: 8px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.is-on i {
        background: var(--kp-success);
        box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 22%, transparent);
      }
    }

    &__switch {
      display: inline-flex;
      align-items: center;
      gap: 10px;
      padding: 6px 6px 6px 14px;
      border: 1px solid var(--el-border-color);
      border-radius: 999px;
      font-size: 13.5px;
      font-weight: 600;
      color: var(--kp-text);
      background: var(--kp-surface);
    }

    &__note {
      margin: 10px 0 0;
      font-size: 12.5px;
      line-height: 1.55;
      color: var(--el-color-warning);
    }

    &__stats {
      display: grid;
      grid-template-columns: repeat(4, minmax(0, 1fr));
      gap: 12px;
      margin: 16px 0 0;
      padding-top: 14px;
      border-top: 1px solid var(--kp-divider);

      div {
        min-width: 0;
      }

      dt {
        font-size: 12px;
        color: var(--kp-text-muted);
      }

      dd {
        display: flex;
        align-items: baseline;
        gap: 8px;
        margin: 4px 0 0;
        font-size: 22px;
        font-weight: 700;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);

        small {
          font-size: 12px;
          font-weight: 500;
          color: var(--kp-text-muted);
        }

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
  }

  @container overview (max-width: 520px) {
    .overview__stats {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
