<script setup lang="ts">
  /**
   * 总览：此刻是否在注入（点 + 一句话原因）、总开关，以及几个一眼要看的数字
   * （生效的规则数、命中的请求、已注入的段落与字节、最近一次命中）。宿主或插件的问题列在下面。
   * 开关只发出事件，请求由面板处理；数字来自插件的 panel.state。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { InjectionState } from '@/api/promptInjection';
  import { formatDateTime, formatNumber } from '@/utils/format';
  import { formatBytes, formatPercent, relativeTime } from './promptInjectionMeta';

  const props = defineProps<{
    state: InjectionState;
    /** 启用且没有问题的规则数 */
    effective: number;
    /** 有问题而不会生效的启用规则数 */
    broken: number;
    switching: boolean;
  }>();
  const emit = defineEmits<{ 'update:enabled': [enabled: boolean] }>();

  type Tone = 'on' | 'warn' | 'idle' | 'bad';
  const live = computed<{ tone: Tone; headline: string; detail: string }>(() => {
    const { status, statusReason } = props.state;
    if (status === 'injecting') {
      return {
        tone: 'on',
        headline: t('正在注入'),
        detail: t('{p0} 条规则生效，共 {p1} 条', {
          p0: props.effective,
          p1: props.state.rules.length,
        }),
      };
    }
    if (status === 'disabled') {
      return { tone: 'idle', headline: t('已关闭'), detail: statusReason || t('总开关已关闭') };
    }
    if (status === 'unavailable') {
      return { tone: 'bad', headline: t('不可用'), detail: statusReason };
    }
    return { tone: 'warn', headline: t('待机'), detail: statusReason };
  });

  const alerts = computed(() => {
    const list: Array<{ key: string; type: 'warning' | 'error' | 'info'; title: string }> = [];
    const { host } = props.state;
    if (!host.extended) {
      list.push({
        key: 'old-host',
        type: 'error',
        title: t('宿主版本过旧，没有提示词注入扩展点 v2，规则不会生效。升级宿主后重载插件。'),
      });
    }
    if (!host.enabled) {
      list.push({
        key: 'host-off',
        type: 'warning',
        title: t(
          '宿主用 STARRY_PROXY_PROMPTINJECTION_ENABLED=false 全局关闭了提示词注入，规则不会生效。',
        ),
      });
    }
    if (host.error) list.push({ key: 'host-error', type: 'warning', title: host.error });
    if (props.broken > 0) {
      list.push({
        key: 'broken',
        type: 'warning',
        title: t('{p0} 条规则有问题，不会生效，详情见规则卡片。', { p0: props.broken }),
      });
    }
    props.state.warnings.forEach((warning, index) =>
      list.push({ key: `warning-${index}`, type: 'info', title: warning }),
    );
    return list;
  });

  const totals = computed(() => props.state.totals);
</script>

<template>
  <section class="overview surface-card" :aria-label="t('提示词注入概览')">
    <div class="overview__head">
      <div class="overview__title">
        <h2>{{ live.headline }}</h2>
        <p class="overview__live" :class="`is-${live.tone}`">
          <i />
          {{ live.detail }}
        </p>
      </div>
      <div class="overview__switch">
        <span>{{ t('启用注入') }}</span>
        <el-switch
          size="large"
          :model-value="state.enabled"
          :loading="switching"
          :disabled="switching"
          :aria-label="t('启用注入')"
          @update:model-value="emit('update:enabled', Boolean($event))"
        />
      </div>
    </div>

    <div v-if="alerts.length" class="overview__alerts">
      <el-alert
        v-for="alert in alerts"
        :key="alert.key"
        :type="alert.type"
        :title="alert.title"
        show-icon
        :closable="false"
      />
    </div>

    <dl class="overview__stats">
      <div>
        <dt>{{ t('规则') }}</dt>
        <dd>
          {{ formatNumber(effective) }}
          <small>{{ t('共 {p0}', { p0: formatNumber(state.rules.length) }) }}</small>
        </dd>
      </div>
      <div>
        <dt>{{ t('命中的请求') }}</dt>
        <dd>
          {{ formatNumber(totals.matched) }}
          <small>
            {{ formatPercent(totals.matched, totals.requests) }} ·
            {{ t('共 {p0}', { p0: formatNumber(totals.requests) }) }}
          </small>
        </dd>
      </div>
      <div>
        <dt>{{ t('已注入') }}</dt>
        <dd>
          {{ formatNumber(totals.applied) }}
          <small>{{ formatBytes(totals.bytes) }}</small>
          <small v-if="totals.skipped > 0" class="is-warning">
            {{ t('跳过 {p0}', { p0: formatNumber(totals.skipped) }) }}
          </small>
        </dd>
      </div>
      <div>
        <dt>{{ t('最近命中') }}</dt>
        <dd
          class="is-text"
          :title="totals.since ? t('统计自 {p0}', { p0: formatDateTime(totals.since) }) : ''"
        >
          {{ relativeTime(totals.lastAt) }}
        </dd>
      </div>
    </dl>
  </section>
</template>

<style scoped lang="scss">
  .overview {
    container: pi-overview / inline-size;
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

      &.is-warn i {
        background: var(--kp-warning);
        box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-warning) 22%, transparent);
      }

      &.is-bad i {
        background: var(--kp-danger);
        box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-danger) 20%, transparent);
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

    &__alerts {
      display: flex;
      flex-direction: column;
      gap: 8px;
      margin-top: 12px;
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
        flex-wrap: wrap;
        align-items: baseline;
        gap: 2px 8px;
        margin: 4px 0 0;
        font-size: 22px;
        font-weight: 700;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);

        &.is-text {
          font-size: 16px;
          line-height: 33px;
        }

        small {
          font-size: 12px;
          font-weight: 500;
          color: var(--kp-text-muted);

          &.is-warning {
            color: var(--kp-warning);
          }
        }
      }
    }
  }

  @container pi-overview (max-width: 560px) {
    .overview__stats {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
