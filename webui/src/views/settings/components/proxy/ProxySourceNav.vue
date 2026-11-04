<script setup lang="ts">
  /**
   * 来源导航：全部节点、手动添加，以及每个订阅（同步状态、节点数、上次同步）。选中一个来源，右侧只列它的节点。
   * 选中的值：'' 全部，MANUAL_SOURCE 手动添加，其余为订阅 ID。
   */
  import { computed } from 'vue';
  import { EditPen, Files, Plus } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { ProxyChannel, ProxySubscription } from '@/api/proxyChannels';
  import { MANUAL_SOURCE, formatRelative } from './helpers';

  const props = defineProps<{
    subscriptions: ProxySubscription[];
    channels: ProxyChannel[];
    /** 正在同步 / 变更的订阅 */
    busy: Set<string>;
  }>();
  const emit = defineEmits<{ 'add-subscription': [] }>();
  const source = defineModel<string>({ default: '' });

  const manualCount = computed(() => props.channels.filter((node) => !node.subscriptionId).length);
  const countOf = computed(() => {
    const counts = new Map<string, number>();
    for (const node of props.channels) {
      if (node.subscriptionId)
        counts.set(node.subscriptionId, (counts.get(node.subscriptionId) ?? 0) + 1);
    }
    return counts;
  });

  function toneOf(subscription: ProxySubscription): 'on' | 'bad' | 'idle' {
    if (subscription.status === 'ERROR' || subscription.lastError) return 'bad';
    return subscription.status === 'ACTIVE' ? 'on' : 'idle';
  }

  function metaOf(subscription: ProxySubscription): string {
    if (subscription.status === 'ERROR' || subscription.lastError) return t('同步失败');
    return subscription.lastSyncedAt
      ? t('上次同步 {p0}', { p0: formatRelative(subscription.lastSyncedAt) })
      : t('尚未同步');
  }
</script>

<template>
  <div class="sources-wrap">
    <nav class="sources" :aria-label="t('来源')">
      <button
        type="button"
        class="source"
        :class="{ 'is-selected': source === '' }"
        :aria-current="source === '' ? 'true' : undefined"
        @click="source = ''"
      >
        <el-icon class="source__icon"><Files /></el-icon>
        <span class="source__name">{{ t('全部节点') }}</span>
        <span class="source__count">{{ channels.length }}</span>
      </button>
      <button
        type="button"
        class="source"
        :class="{ 'is-selected': source === MANUAL_SOURCE }"
        :aria-current="source === MANUAL_SOURCE ? 'true' : undefined"
        @click="source = MANUAL_SOURCE"
      >
        <el-icon class="source__icon"><EditPen /></el-icon>
        <span class="source__name">{{ t('手动添加') }}</span>
        <span class="source__count">{{ manualCount }}</span>
      </button>

      <div class="sources__group">
        <span>{{ t('订阅') }}</span>
        <el-tooltip :content="t('导入订阅')" placement="top">
          <el-button
            text
            circle
            size="small"
            :icon="Plus"
            :aria-label="t('导入订阅')"
            @click="emit('add-subscription')"
          />
        </el-tooltip>
      </div>

      <button
        v-for="sub in subscriptions"
        :key="sub.subscriptionId"
        type="button"
        class="source source--subscription"
        :class="{ 'is-selected': source === sub.subscriptionId }"
        :aria-current="source === sub.subscriptionId ? 'true' : undefined"
        @click="source = sub.subscriptionId"
      >
        <i class="source__dot" :class="`is-${toneOf(sub)}`" aria-hidden="true" />
        <span class="source__name" :title="sub.name">{{ sub.name }}</span>
        <span class="source__count">{{ countOf.get(sub.subscriptionId) ?? 0 }}</span>
        <small
          class="source__meta"
          :class="{ 'is-bad': toneOf(sub) === 'bad', 'is-busy': busy.has(sub.subscriptionId) }"
        >
          {{ busy.has(sub.subscriptionId) ? t('同步中…') : metaOf(sub) }}
        </small>
      </button>
      <p v-if="!subscriptions.length" class="sources__empty">{{ t('还没有订阅') }}</p>
    </nav>
  </div>
</template>

<style scoped lang="scss">
  .sources-wrap {
    container: proxy-sources / inline-size;
    min-width: 0;
  }

  .sources {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;

    &__group {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin: 12px 4px 2px 12px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__empty {
      margin: 4px 12px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }
  }

  .source {
    display: grid;
    grid-template-columns: 18px minmax(0, 1fr) auto;
    align-items: center;
    column-gap: 8px;
    width: 100%;
    padding: 8px 10px 8px 12px;
    border: 0;
    border-radius: 8px;
    font: inherit;
    font-size: 13.5px;
    text-align: left;
    color: var(--kp-text-secondary);
    background: transparent;
    cursor: pointer;
    transition:
      color 0.16s ease,
      background-color 0.16s ease;

    &:hover {
      color: var(--kp-text);
      background: color-mix(in srgb, var(--kp-text-muted) 9%, transparent);
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: -2px;
    }

    &.is-selected {
      font-weight: 600;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);

      .source__count {
        color: inherit;
      }
    }

    &__icon {
      font-size: 15px;
    }

    &__name {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__count {
      font-size: 12px;
      font-weight: 500;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__dot {
      justify-self: center;
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: var(--kp-text-muted);

      &.is-on {
        background: var(--kp-success);
      }

      &.is-bad {
        background: var(--kp-danger);
      }
    }

    &__meta {
      grid-column: 2 / -1;
      margin-top: 1px;
      overflow: hidden;
      font-size: 11.5px;
      font-weight: 400;
      color: var(--kp-text-muted);
      text-overflow: ellipsis;
      white-space: nowrap;

      &.is-bad {
        color: var(--kp-danger);
      }

      &.is-busy {
        color: var(--kp-primary);
      }
    }
  }

  /* 放在节点上方、整行宽时：来源排成一行，可以横向滚动 */
  @container proxy-sources (min-width: 320px) {
    .sources {
      flex-direction: row;
      align-items: center;
      gap: 6px;
      overflow-x: auto;
      scrollbar-width: thin;

      &__group {
        flex: 0 0 auto;
        gap: 4px;
        margin: 0 0 0 6px;
        padding-left: 10px;
        border-left: 1px solid var(--kp-divider);
      }

      &__empty {
        flex: 0 0 auto;
        white-space: nowrap;
      }
    }

    .source {
      flex: 0 0 auto;
      width: auto;
      grid-template-columns: auto auto auto;
      padding: 6px 12px;
      border: 1px solid var(--el-border-color);
      border-radius: 999px;

      &.is-selected {
        border-color: var(--kp-primary);
      }

      &__meta {
        display: none;
      }

      &__name {
        max-width: 160px;
      }
    }
  }
</style>
