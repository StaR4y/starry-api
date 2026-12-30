<script setup lang="ts">
  /**
   * 总览：插件此刻的状态（运行中 / 宿主版本不支持 / 未向宿主注册，附插件给的说明；号池因上游限制账号而暂停派发时，
   * 最上面有一条黄色提示）、厂商与模型名前缀、
   * 账号 / 模型 / 未定价的数量、上一次模型同步的结果，以及「同步模型」按钮（下拉里是「重新登记全部」）。
   * 数字来自插件的 panel.state；按钮只调面板里的操作。
   */
  import { computed } from 'vue';
  import { ArrowDown, Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { formatNumber } from '@/utils/format';
  import {
    catalogFull,
    lastSyncView,
    overviewStats,
    pluginHealth,
    poolHoldHint,
    poolHoldTitle,
  } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  const panel = useWorkBuddyPanel();
  const state = computed(() => panel.state.value);
  const health = computed(() => (state.value ? pluginHealth(state.value.plugin) : null));
  const stats = computed(() => (state.value ? overviewStats(state.value) : null));
  const sync = computed(() =>
    state.value ? lastSyncView(state.value.models, panel.now.value) : null,
  );
  const syncing = computed(() => panel.isBusy('sync'));

  function onCommand(command: string | number | object) {
    if (command === 'force') void panel.resyncAll();
  }
</script>

<template>
  <section
    v-if="state && health && stats && sync"
    class="overview surface-card"
    :aria-label="t('WorkBuddy 概览')"
  >
    <!-- 号池因上游限制账号而暂停派发：管理员只能从这里知道全部请求都停了，所以放在最上面 -->
    <el-alert
      v-if="health.hold"
      class="overview__hold"
      type="warning"
      show-icon
      :closable="false"
      :title="poolHoldTitle(health.hold)"
      :description="poolHoldHint()"
    />

    <div class="overview__head">
      <div class="overview__title">
        <h2>{{ health.headline }}</h2>
        <p class="overview__live" :class="`is-${health.tone}`">
          <i aria-hidden="true" />
          <span>{{ health.detail }}</span>
        </p>
        <p class="overview__meta">
          <span>{{ state.vendor.name }}</span>
          <span>{{ t('调用时模型名加前缀 {p0}', { p0: state.vendor.modelPrefix }) }}</span>
          <span v-if="state.plugin.version">v{{ state.plugin.version }}</span>
        </p>
      </div>
      <div class="overview__sync">
        <el-button
          type="primary"
          :icon="Refresh"
          :loading="syncing"
          :disabled="syncing"
          @click="panel.syncModels(false)"
        >
          {{ t('同步模型') }}
        </el-button>
        <el-dropdown
          trigger="click"
          placement="bottom-end"
          :disabled="syncing"
          @command="onCommand"
        >
          <el-button
            type="primary"
            :icon="ArrowDown"
            :disabled="syncing"
            :aria-label="t('更多同步选项')"
          />
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="force">{{ t('重新登记全部') }}</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </div>

    <el-alert
      v-if="catalogFull(state.models)"
      class="overview__alert"
      type="warning"
      show-icon
      :closable="false"
      :title="t('宿主的自定义模型目录已满，新模型无法登记。先清理不用的模型。')"
    />

    <dl class="overview__stats">
      <div>
        <dt>{{ t('账号') }}</dt>
        <dd>
          {{ formatNumber(stats.accounts) }}
          <small v-if="stats.attention > 0" class="is-warning">
            {{ t('{p0} 个需处理', { p0: formatNumber(stats.attention) }) }}
          </small>
        </dd>
      </div>
      <div>
        <dt>{{ t('模型') }}</dt>
        <dd>
          {{ formatNumber(stats.models) }}
          <small>{{ t('启用 {p0}', { p0: formatNumber(stats.enabled) }) }}</small>
        </dd>
      </div>
      <div>
        <dt>{{ t('未定价') }}</dt>
        <dd :class="{ 'is-warning': stats.unpriced > 0 }">{{ formatNumber(stats.unpriced) }}</dd>
      </div>
      <div>
        <dt>{{ t('上次同步') }}</dt>
        <dd class="is-text">
          <span class="overview__tag" :class="`is-${sync.tone}`">{{ sync.label }}</span>
          <time v-if="sync.timeText" :title="sync.timeAbsolute">{{ sync.timeText }}</time>
          <span v-if="sync.note" class="overview__note" :title="sync.note">{{ sync.note }}</span>
        </dd>
      </div>
    </dl>
  </section>
</template>

<style scoped lang="scss">
  .overview {
    container: wb-overview / inline-size;
    padding: 18px 22px 16px;

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px 24px;
    }

    &__title {
      flex: 1 1 260px;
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
      align-items: flex-start;
      gap: 8px;
      margin: 6px 0 0;
      font-size: 13px;
      line-height: 1.5;
      color: var(--kp-text-secondary);

      i {
        flex: 0 0 auto;
        width: 8px;
        height: 8px;
        margin-top: 6px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      span {
        min-width: 0;
        overflow-wrap: anywhere;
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

    &__meta {
      display: flex;
      flex-wrap: wrap;
      gap: 2px 14px;
      margin: 4px 0 0;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__sync {
      display: inline-flex;
      align-items: center;

      :deep(.el-button + .el-dropdown),
      :deep(.el-dropdown .el-button) {
        margin-left: 0;
      }

      /* 两个按钮拼成一个：主按钮右侧、箭头左侧不要圆角 */
      > .el-button {
        border-top-right-radius: 0;
        border-bottom-right-radius: 0;
      }

      :deep(.el-dropdown > .el-button) {
        border-top-left-radius: 0;
        border-bottom-left-radius: 0;
        border-left-color: color-mix(in srgb, #fff 40%, transparent);
      }
    }

    &__alert {
      margin-top: 12px;
    }

    &__hold {
      margin-bottom: 14px;

      /* 窄屏上折行时不要把「分钟」拆开、也不要留下孤零零的一两个字 */
      :deep(.el-alert__title) {
        font-size: 14px;
        font-weight: 600;
        text-wrap: balance;
      }

      :deep(.el-alert__description) {
        margin-top: 4px;
        line-height: 1.5;
        text-wrap: pretty;
      }
    }

    &__stats {
      display: grid;
      grid-template-columns: repeat(4, minmax(0, 1fr));
      gap: 12px;
      margin: 16px 0 0;
      padding-top: 14px;
      border-top: 1px solid var(--kp-divider);

      > div {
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

        &.is-warning {
          color: var(--el-color-warning);
        }

        &.is-text {
          gap: 4px 8px;
          font-size: 14px;
          font-weight: 500;
          line-height: 33px;
        }

        small {
          font-size: 12px;
          font-weight: 500;
          color: var(--kp-text-muted);

          &.is-warning {
            color: var(--el-color-warning);
          }
        }
      }
    }

    &__tag {
      padding: 1px 9px;
      border-radius: 999px;
      font-size: 12px;
      line-height: 20px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 16%, transparent);

      &.is-ok {
        color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-success) 14%, transparent);
      }

      &.is-failed {
        color: var(--el-color-danger);
        background: color-mix(in srgb, var(--kp-danger) 12%, transparent);
      }
    }

    &__note {
      display: -webkit-box;
      flex: 0 0 100%;
      overflow: hidden;
      font-size: 12px;
      font-weight: 400;
      line-height: 1.5;
      color: var(--kp-text-muted);
      overflow-wrap: anywhere;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
    }
  }

  @container wb-overview (max-width: 600px) {
    .overview__stats {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
