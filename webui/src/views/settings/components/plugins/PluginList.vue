<script setup lang="ts">
  /**
   * 已安装的插件，一个一行：运行状态、给服务添了什么、近 24 小时调用了多少次接口、失败的原因，以及启停、重载、配置、调试。
   * 只发出事件；请求、确认和对话框由页面处理。
   */
  import { computed } from 'vue';
  import {
    Delete,
    Document,
    Monitor,
    MoreFilled,
    Refresh,
    Setting,
    Tickets,
    Upload,
    VideoPause,
    VideoPlay,
  } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { serverText } from '@/i18n/serverText';
  import type { PluginAuditSummary, PluginInfo } from '@/api/plugins';
  import { formatDateTime, formatNumber } from '@/utils/format';
  import { formatRelative } from '../proxy/helpers';
  import { formatSize, providedBy, stateView } from './pluginMeta';

  const props = defineProps<{
    plugins: PluginInfo[];
    summary: PluginAuditSummary | null;
    /** 开发者模式开着、也没有被部署配置停用 */
    editable: boolean;
    /** 正在执行操作的插件 */
    busy: Set<string>;
    uploading: boolean;
  }>();
  const emit = defineEmits<{
    action: [plugin: PluginInfo, operation: 'start' | 'stop' | 'reload' | 'remove'];
    configure: [plugin: PluginInfo];
    debug: [plugin: PluginInfo];
    /** usage 为 true：从调用次数点进来的，只看插件自己的调用 */
    audit: [plugin: PluginInfo, usage: boolean];
    logs: [plugin: PluginInfo];
    upload: [];
  }>();

  const rows = computed(() =>
    props.plugins.map((plugin) => {
      const blocked = plugin.state === 'RESTART_REQUIRED';
      const moving = ['STARTING', 'STOPPING'].includes(plugin.state);
      const running = plugin.state === 'STARTED';
      const locked = !props.editable || moving || props.busy.has(plugin.id);
      return {
        plugin,
        state: stateView(plugin.state),
        since: running && plugin.startedAt ? plugin.startedAt : '',
        provides: providedBy(plugin.provides),
        usage: props.summary?.plugins.find((item) => item.pluginId === plugin.id) ?? null,
        stoppable: running || blocked,
        toggleLabel: blocked ? t('重试清理') : running ? t('停止') : t('启动'),
        locked,
        reloadable: !locked && !blocked,
        debuggable: !locked && running,
      };
    }),
  );

  function onCommand(plugin: PluginInfo, command: string) {
    if (command === 'audit') emit('audit', plugin, false);
    else if (command === 'logs') emit('logs', plugin);
    else if (command === 'remove') emit('action', plugin, 'remove');
  }
</script>

<template>
  <div v-if="!plugins.length" class="empty surface-card">
    <strong>{{ t('还没有安装插件') }}</strong>
    <p>
      {{
        editable
          ? t('上传插件的 JAR 包。安装后保持停止，由你来启动。')
          : t('开启开发者模式后可以上传插件。')
      }}
    </p>
    <el-button
      v-if="editable"
      type="primary"
      :icon="Upload"
      :loading="uploading"
      @click="emit('upload')"
    >
      {{ t('上传 JAR') }}
    </el-button>
  </div>

  <ul v-else class="plugins surface-card" :aria-label="t('已安装插件')">
    <li v-for="row in rows" :key="row.plugin.id" class="plugin">
      <div class="plugin__main">
        <div class="plugin__title">
          <strong>{{ row.plugin.id }}</strong>
          <code>{{ row.plugin.version }}</code>
          <span class="plugin__state" :class="`tone-${row.state.tone}`"><i />{{ row.state.label }}</span>
          <small v-if="row.since" :title="formatDateTime(row.since)">
            {{ t('{p0}启动', { p0: formatRelative(row.since) }) }}
          </small>
        </div>
        <p class="plugin__text">
          {{ row.plugin.description || row.plugin.provider || t('本地插件') }}
        </p>
        <p v-if="row.plugin.error" class="plugin__error">
          <span>{{ serverText(row.plugin.error) }}</span>
          <button type="button" @click="emit('logs', row.plugin)">{{ t('看运行日志') }}</button>
        </p>
        <ul v-if="row.provides.length" class="plugin__provides" :aria-label="t('提供的功能')">
          <li v-for="name in row.provides" :key="name">{{ name }}</li>
        </ul>
        <p class="plugin__meta">
          <span v-if="row.plugin.provider && row.plugin.description">{{ row.plugin.provider }}</span>
          <span>{{ formatSize(row.plugin.size) }}</span>
          <span :title="formatDateTime(row.plugin.installedAt)">
            {{ t('{p0}安装', { p0: formatRelative(row.plugin.installedAt) }) }}
          </span>
          <span :title="row.plugin.sha256">SHA-256 <code>{{ row.plugin.sha256.slice(0, 12) }}</code></span>
          <span v-if="row.plugin.autoStart">{{ t('随服务启动') }}</span>
        </p>
      </div>

      <button
        v-if="row.usage"
        type="button"
        class="plugin__usage"
        :title="t('查看这个插件的接口调用')"
        @click="emit('audit', row.plugin, true)"
      >
        <strong>{{ formatNumber(row.usage.calls) }}</strong>
        <span>{{ t('24 小时内的调用') }}</span>
        <em v-if="row.usage.denied" class="is-warning">
          {{ t('{p0} 次被拒绝', { p0: formatNumber(row.usage.denied) }) }}
        </em>
        <em v-if="row.usage.failed" class="is-danger">
          {{ t('{p0} 次失败', { p0: formatNumber(row.usage.failed) }) }}
        </em>
      </button>

      <div class="plugin__actions">
        <el-button
          class="plugin__toggle"
          :icon="row.stoppable ? VideoPause : VideoPlay"
          :type="row.stoppable ? undefined : 'primary'"
          :plain="!row.stoppable"
          :loading="busy.has(row.plugin.id)"
          :disabled="row.locked"
          @click="emit('action', row.plugin, row.stoppable ? 'stop' : 'start')"
        >
          {{ row.toggleLabel }}
        </el-button>
        <el-tooltip :content="t('重载')" placement="top" :trigger-keys="[]">
          <el-button
            text
            circle
            :icon="Refresh"
            :disabled="!row.reloadable"
            :aria-label="t('重载')"
            @click="emit('action', row.plugin, 'reload')"
          />
        </el-tooltip>
        <el-tooltip :content="t('配置')" placement="top" :trigger-keys="[]">
          <el-button
            text
            circle
            :icon="Setting"
            :disabled="!editable || busy.has(row.plugin.id)"
            :aria-label="t('配置')"
            @click="emit('configure', row.plugin)"
          />
        </el-tooltip>
        <el-tooltip :content="t('调试')" placement="top" :trigger-keys="[]">
          <el-button
            text
            circle
            :icon="Monitor"
            :disabled="!row.debuggable"
            :aria-label="t('调试')"
            @click="emit('debug', row.plugin)"
          />
        </el-tooltip>
        <el-dropdown trigger="click" @command="onCommand(row.plugin, $event)">
          <el-button text circle :icon="MoreFilled" :aria-label="t('更多操作')" />
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="audit" :icon="Tickets">{{ t('操作审计') }}</el-dropdown-item>
              <el-dropdown-item command="logs" :icon="Document">{{ t('运行日志') }}</el-dropdown-item>
              <el-dropdown-item
                command="remove"
                :icon="Delete"
                :disabled="row.locked"
                divided
                class="plugin-danger"
              >
                {{ t('移除') }}
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </li>
  </ul>
</template>

<style scoped lang="scss">
  .empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    padding: 44px 20px;
    text-align: center;

    strong {
      font-size: 15px;
      color: var(--kp-text);
    }

    p {
      margin: 0 0 8px;
      font-size: 13px;
      color: var(--kp-text-muted);
    }
  }

  .plugins {
    container: plugin-list / inline-size;
    margin: 0;
    padding: 2px 0;
    list-style: none;
  }

  .plugin {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto auto;
    align-items: center;
    column-gap: 20px;
    padding: 16px 20px;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__main {
      display: flex;
      flex-direction: column;
      gap: 6px;
      min-width: 0;
    }

    &__title {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 4px 10px;

      strong {
        font-size: 15px;
        font-weight: 650;
        color: var(--kp-text);
        overflow-wrap: anywhere;
      }

      code {
        font-size: 12px;
        color: var(--kp-text-muted);
      }

      small {
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__state {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      margin-left: 4px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      white-space: nowrap;

      i {
        width: 8px;
        height: 8px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.tone-success i {
        background: var(--kp-success);
        box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 18%, transparent);
      }

      &.tone-info i {
        background: var(--kp-primary);
      }

      &.tone-danger {
        color: var(--el-color-danger);

        i {
          background: var(--kp-danger);
        }
      }
    }

    &__text {
      margin: 0;
      font-size: 13px;
      line-height: 1.55;
      color: var(--kp-text-secondary);
      overflow-wrap: anywhere;
    }

    &__error {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 2px 10px;
      margin: 0;
      padding: 7px 12px;
      border-radius: 8px;
      font-size: 12.5px;
      line-height: 1.55;
      color: var(--el-color-danger);
      background: color-mix(in srgb, var(--kp-danger) 8%, transparent);
      overflow-wrap: anywhere;

      button {
        padding: 0;
        border: 0;
        font: inherit;
        color: var(--kp-primary);
        background: none;
        cursor: pointer;

        &:hover,
        &:focus-visible {
          text-decoration: underline;
        }
      }
    }

    &__provides {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      margin: 0;
      padding: 0;
      list-style: none;

      li {
        padding: 1px 8px;
        border-radius: 5px;
        font-size: 11.5px;
        line-height: 18px;
        color: color-mix(in srgb, var(--kp-primary) 78%, var(--kp-text));
        background: var(--kp-primary-soft);
      }
    }

    &__meta {
      display: flex;
      flex-wrap: wrap;
      gap: 2px 14px;
      margin: 0;
      font-size: 11.5px;
      color: var(--kp-text-muted);
    }

    &__usage {
      display: flex;
      flex-direction: column;
      align-items: flex-end;
      padding: 6px 10px;
      border: 0;
      border-radius: 8px;
      font: inherit;
      text-align: right;
      color: var(--kp-text-muted);
      background: none;
      cursor: pointer;
      transition: background-color 0.16s ease;

      strong {
        font-size: 17px;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }

      span,
      em {
        font-size: 11.5px;
        font-style: normal;
        white-space: nowrap;
      }

      .is-warning {
        color: var(--el-color-warning);
      }

      .is-danger {
        color: var(--el-color-danger);
      }

      &:hover {
        background: color-mix(in srgb, var(--kp-primary) 8%, transparent);
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: -2px;
      }
    }

    &__actions {
      // 没有调用数的行里，按钮也和别的行对齐
      grid-column: 3;
      display: flex;
      align-items: center;
      gap: 2px;

      .el-button {
        margin: 0;
      }

      .plugin__toggle {
        margin-right: 6px;
      }
    }
  }

  :deep(.plugin-danger:not(.is-disabled)) {
    color: var(--el-color-danger);
  }

  @container plugin-list (max-width: 720px) {
    .plugin {
      grid-template-columns: minmax(0, 1fr);
      row-gap: 10px;
      padding: 14px 16px;

      &__usage {
        flex-flow: row wrap;
        align-items: baseline;
        gap: 2px 8px;
        justify-self: start;
        margin-left: -10px;
        text-align: left;
      }

      &__actions {
        grid-column: 1;
      }
    }
  }
</style>
