<script setup lang="ts">
  /**
   * 插件开发页的概览：开发者模式的状态和开关，运行中的插件数，近 24 小时插件接口的调用次数（点数字看对应的审计），
   * 以及没能清理干净、需要重启服务的插件。
   *
   * 开关只发出 toggle 事件，确认和请求由页面处理。调用次数取不到时只少这几个数字，其余照常。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { PluginAuditSummary, PluginStatus } from '@/api/plugins';
  import { formatDateTime, formatNumber } from '@/utils/format';
  import { restartText } from './pluginMeta';

  const props = defineProps<{
    status: PluginStatus;
    summary: PluginAuditSummary | null;
    switching: boolean;
  }>();
  const emit = defineEmits<{
    toggle: [enabled: boolean];
    /** 去操作审计，带上来源或结果 */
    audit: [filter: { source?: string; outcome?: string }];
  }>();

  const mode = computed(() => {
    if (props.status.runtimeDisabled) {
      return {
        tone: 'locked',
        title: t('部署配置停用了插件'),
        note: t('服务启动时设置了 STARRY_PLUGINS_DISABLED=true，控制台不能解除。'),
      };
    }
    if (props.status.developerMode) {
      return {
        tone: 'on',
        title: t('开发者模式已开启'),
        note: t('插件和服务在同一个进程里，能读写全部数据、文件和网络。只运行你信任的代码。'),
      };
    }
    return {
      tone: 'off',
      title: t('开发者模式已关闭'),
      note: t('第三方插件不会加载。'),
    };
  });

  const running = computed(
    () => props.status.plugins.filter((plugin) => plugin.state === 'STARTED').length,
  );

  const usage = computed(() => {
    const summary = props.summary;
    if (!summary) return [];
    return [
      {
        key: 'management',
        label: t('管理员的调用'),
        value: summary.management.calls,
        filter: { source: 'MANAGEMENT' },
      },
      {
        key: 'plugin',
        label: t('插件的调用'),
        value: summary.plugin.calls,
        filter: { source: 'PLUGIN' },
      },
      {
        key: 'denied',
        label: t('被拒绝'),
        value: summary.management.denied + summary.plugin.denied,
        tone: 'warning',
        filter: { outcome: 'DENIED' },
      },
      {
        key: 'failed',
        label: t('失败'),
        value: summary.management.failed + summary.plugin.failed,
        tone: 'danger',
        filter: { outcome: 'FAILED,TIMEOUT' },
      },
    ];
  });
</script>

<template>
  <section class="overview surface-card" :aria-label="t('插件概览')">
    <div class="overview__mode">
      <i class="overview__dot" :class="`is-${mode.tone}`" aria-hidden="true" />
      <div class="overview__text">
        <strong>{{ mode.title }}</strong>
        <p>{{ mode.note }}</p>
      </div>
      <el-switch
        class="overview__switch"
        :model-value="status.developerMode"
        :loading="switching"
        :disabled="switching || (status.runtimeDisabled && !status.developerMode)"
        :aria-label="t('开发者模式')"
        @change="emit('toggle', Boolean($event))"
      />
    </div>

    <div class="overview__numbers">
      <div class="overview__running">
        <span class="overview__label">{{ t('正在运行') }}</span>
        <p>
          <strong>{{ formatNumber(running) }}</strong>
          <span>/ {{ t('{p0} 个插件', { p0: formatNumber(status.plugins.length) }) }}</span>
        </p>
      </div>
      <div v-if="usage.length" class="overview__usage">
        <span class="overview__label">{{ t('近 24 小时的接口调用') }}</span>
        <ul>
          <li v-for="item in usage" :key="item.key">
            <button
              type="button"
              :class="item.value > 0 && item.tone ? `is-${item.tone}` : ''"
              @click="emit('audit', item.filter)"
            >
              <strong>{{ formatNumber(item.value) }}</strong>
              <span>{{ item.label }}</span>
            </button>
          </li>
        </ul>
      </div>
    </div>

    <div v-if="status.restartRequired" class="overview__restart" role="alert">
      <strong>{{ t('有插件没有清理干净，重启服务后才能再启动它们') }}</strong>
      <ul>
        <li v-for="reason in status.restartReasons" :key="`${reason.pluginId}:${reason.code}`">
          <b>{{ reason.pluginId }}</b>
          <span>{{ restartText(reason) }}</span>
          <small>
            <code>{{ reason.operation }} / {{ reason.code }}</code>
            {{ formatDateTime(reason.at) }}
          </small>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .overview {
    container: plugin-overview / inline-size;
    padding: 0;
    overflow: hidden;

    &__mode {
      display: flex;
      align-items: flex-start;
      gap: 14px;
      padding: 18px 22px;
    }

    &__dot {
      flex: 0 0 auto;
      width: 10px;
      height: 10px;
      margin-top: 6px;
      border-radius: 50%;

      &.is-on {
        background: var(--kp-success);
        box-shadow: 0 0 0 4px color-mix(in srgb, var(--kp-success) 20%, transparent);
      }

      &.is-off {
        box-shadow: inset 0 0 0 1.5px var(--kp-text-muted);
      }

      &.is-locked {
        background: var(--kp-warning);
        box-shadow: 0 0 0 4px color-mix(in srgb, var(--kp-warning) 20%, transparent);
      }
    }

    &__text {
      flex: 1 1 auto;
      min-width: 0;

      strong {
        font-size: 16px;
        font-weight: 650;
        color: var(--kp-text);
      }

      p {
        margin: 3px 0 0;
        font-size: 12.5px;
        line-height: 1.6;
        color: var(--kp-text-muted);
      }
    }

    &__switch {
      flex: 0 0 auto;
    }

    &__numbers {
      display: grid;
      grid-template-columns: minmax(150px, 0.3fr) minmax(0, 1fr);
      border-top: 1px solid var(--kp-divider);
      background: color-mix(in srgb, var(--kp-primary) 3%, transparent);
    }

    &__label {
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__running {
      padding: 14px 22px 16px;

      p {
        display: flex;
        align-items: baseline;
        gap: 7px;
        margin: 6px 0 0;
      }

      strong {
        font-size: 24px;
        font-weight: 700;
        line-height: 1.1;
        letter-spacing: -0.02em;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }

      p span {
        font-size: 13px;
        color: var(--kp-text-secondary);
      }
    }

    &__usage {
      min-width: 0;
      padding: 14px 14px 10px 22px;
      border-left: 1px solid var(--kp-divider);

      /* 数字大到一行放不下时换行，不裁掉 */
      ul {
        display: flex;
        flex-wrap: wrap;
        gap: 4px;
        margin: 2px 0 0 -10px;
        padding: 0;
        list-style: none;
      }

      li {
        flex: 1 1 22%;
        min-width: max-content;
      }

      button {
        display: flex;
        align-items: baseline;
        gap: 7px;
        width: 100%;
        padding: 4px 10px;
        border: 0;
        border-radius: 8px;
        font: inherit;
        text-align: left;
        color: var(--kp-text-secondary);
        background: none;
        cursor: pointer;
        transition: background-color 0.16s ease;

        strong {
          font-size: 24px;
          font-weight: 700;
          line-height: 1.1;
          letter-spacing: -0.02em;
          font-variant-numeric: tabular-nums;
          color: var(--kp-text);
        }

        span {
          font-size: 13px;
          white-space: nowrap;
        }

        &:hover {
          background: color-mix(in srgb, var(--kp-primary) 9%, transparent);
        }

        &:focus-visible {
          outline: 2px solid var(--kp-primary);
          outline-offset: -2px;
        }

        &.is-warning strong {
          color: var(--kp-warning);
        }

        &.is-danger strong {
          color: var(--kp-danger);
        }
      }
    }

    &__restart {
      padding: 14px 22px 16px;
      border-top: 1px solid color-mix(in srgb, var(--kp-danger) 30%, transparent);
      font-size: 13px;
      background: color-mix(in srgb, var(--kp-danger) 7%, transparent);

      > strong {
        color: var(--el-color-danger);
      }

      ul {
        display: flex;
        flex-direction: column;
        gap: 8px;
        max-height: 220px;
        margin: 8px 0 0;
        padding: 0;
        overflow-y: auto;
        list-style: none;
      }

      li {
        display: flex;
        flex-wrap: wrap;
        align-items: baseline;
        gap: 2px 10px;
        color: var(--kp-text-secondary);
        overflow-wrap: anywhere;
      }

      b {
        color: var(--kp-text);
      }

      small {
        font-size: 11.5px;
        color: var(--kp-text-muted);
      }
    }
  }

  @container plugin-overview (max-width: 760px) {
    .overview__numbers {
      grid-template-columns: minmax(0, 1fr);
    }

    .overview__usage {
      border-top: 1px solid var(--kp-divider);
      border-left: 0;
    }
  }

  @container plugin-overview (max-width: 560px) {
    .overview__usage li {
      flex-basis: 40%;
    }
  }
</style>
