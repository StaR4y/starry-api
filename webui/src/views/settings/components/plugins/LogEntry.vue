<script setup lang="ts">
  /**
   * 运行日志的一行：时刻、级别、来源、插件，然后是事件（或接口）、说明和字段；有异常时可以展开堆栈。
   * 三种来源整理成同一个样子（见 pluginMeta 的 logLine）。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { PluginLog } from '@/api/plugins';
  import { formatDateTime } from '@/utils/format';
  import { clock, logLine, logSourceLabel, shortType } from './pluginMeta';

  const props = defineProps<{ entry: PluginLog; showPlugin: boolean }>();
  const line = computed(() => logLine(props.entry));
  const source = computed(() => props.entry.source ?? 'PLUGIN');

  /** 摘要太长，行里只写开头；全文在悬停提示和导出里 */
  const shown = (name: string, value: string) => (name === 'sha256' ? value.slice(0, 12) : value);
</script>

<template>
  <div class="entry" :class="[`is-${entry.level.toLowerCase()}`, { 'has-plugin': showPlugin }]">
    <time :datetime="entry.at" :title="formatDateTime(entry.at)">{{ clock(entry.at, true) }}</time>
    <span class="entry__level">{{ entry.level }}</span>
    <span class="entry__source">{{ logSourceLabel(source) }}</span>
    <span v-if="showPlugin" class="entry__plugin" :title="entry.pluginId">
      {{ entry.pluginId || '—' }}
    </span>
    <div class="entry__text">
      <b v-if="line.title">{{ line.title }}</b>
      <code v-if="line.code">{{ line.code }}</code>
      <span v-if="line.message">{{ line.message }}</span>
      <span v-for="[name, value] in line.fields" :key="name" class="entry__field" :title="value">
        <i>{{ name }}=</i>{{ shown(name, value) }}
      </span>
      <details v-if="entry.error" class="entry__error">
        <summary>
          <span :title="entry.error.type">{{ shortType(entry.error.type) }}</span>
          <template v-for="cause in entry.error.causes" :key="cause">
            ← <span :title="cause">{{ shortType(cause) }}</span>
          </template>
          <small>{{ t('堆栈 {p0} 行', { p0: entry.error.frames.length }) }}</small>
        </summary>
        <pre>{{ entry.error.type }}{{ '\n' }}{{ entry.error.frames.join('\n') }}</pre>
      </details>
    </div>
  </div>
</template>

<style scoped lang="scss">
  .entry {
    display: grid;
    grid-template-columns: 92px 44px 36px minmax(0, 1fr);
    column-gap: 12px;
    align-items: baseline;
    padding: 4px 16px;
    font-size: 12.5px;
    line-height: 1.65;

    &.has-plugin {
      grid-template-columns: 92px 44px 36px minmax(96px, 0.16fr) minmax(0, 1fr);
    }

    &:hover {
      background: color-mix(in srgb, var(--kp-primary) 5%, transparent);
    }

    &.is-warn {
      background: color-mix(in srgb, var(--kp-warning) 8%, transparent);
    }

    &.is-error {
      background: color-mix(in srgb, var(--kp-danger) 8%, transparent);
    }

    time {
      font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
      font-size: 12px;
      color: var(--kp-text-muted);
      white-space: nowrap;
    }

    &__level {
      font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
      font-size: 11.5px;
      font-weight: 650;
      color: var(--kp-text-secondary);
    }

    &.is-debug &__level {
      font-weight: 500;
      color: var(--kp-text-muted);
    }

    &.is-warn &__level {
      color: var(--el-color-warning);
    }

    &.is-error &__level {
      color: var(--el-color-danger);
    }

    &__source {
      font-size: 12px;
      color: var(--kp-text-muted);
      white-space: nowrap;
    }

    &__plugin {
      overflow: hidden;
      color: var(--kp-text-secondary);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__text {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 0 10px;
      min-width: 0;
      color: var(--kp-text);
      overflow-wrap: anywhere;

      > span {
        min-width: 0;
      }

      b {
        font-weight: 600;
      }

      code {
        font-size: 11.5px;
        color: var(--kp-text-secondary);
        overflow-wrap: anywhere;
      }
    }

    &__field {
      font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
      font-size: 11.5px;
      color: var(--kp-text-secondary);

      i {
        font-style: normal;
        color: var(--kp-text-muted);
      }
    }

    &__error {
      flex: 1 1 100%;
      min-width: 0;

      summary {
        width: fit-content;
        max-width: 100%;
        color: var(--el-color-danger);
        cursor: pointer;
      }

      small {
        margin-left: 6px;
        color: var(--kp-text-muted);
      }

      pre {
        margin: 4px 0 6px;
        padding: 10px 12px;
        overflow-x: auto;
        border-radius: 8px;
        font-size: 11.5px;
        line-height: 1.6;
        color: var(--kp-text-secondary);
        background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);
      }
    }
  }

  @container plugin-logs (max-width: 720px) {
    .entry,
    .entry.has-plugin {
      grid-template-columns: auto auto auto minmax(0, 1fr);
      row-gap: 1px;
      padding: 7px 14px;
      border-bottom: 1px solid var(--kp-divider);
    }

    .entry__text {
      grid-column: 1 / -1;
    }
  }
</style>
