<script setup lang="ts">
  /** 订阅来源：状态、节点数、上次同步与错误，以及同步 / 重命名 / 删除。 */
  import { Delete, Edit, Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import StatusTag from '@/components/StatusTag.vue';
  import type { ProxySubscription } from '@/api/proxyChannels';
  import { formatDateTime } from '@/utils/format';
  import { formatRelative } from './helpers';

  defineProps<{ subscriptions: ProxySubscription[]; busy: Set<string> }>();
  const emit = defineEmits<{
    sync: [id: string];
    rename: [subscription: ProxySubscription];
    remove: [subscription: ProxySubscription];
    show: [id: string];
  }>();

  function statusOf(subscription: ProxySubscription) {
    if (subscription.status === 'ACTIVE') return { label: t('正常'), tone: 'success' as const };
    if (subscription.status === 'ERROR') return { label: t('同步失败'), tone: 'danger' as const };
    return { label: t('待同步'), tone: 'info' as const };
  }
</script>

<template>
  <section class="subscription-section">
    <h3 class="section-title">
      {{ t('订阅来源') }}<span class="section-count">{{ subscriptions.length }}</span>
    </h3>
    <div class="subscription-grid">
      <article
        v-for="sub in subscriptions"
        :key="sub.subscriptionId"
        class="subscription surface-card"
        :class="{ 'is-error': !!sub.lastError }"
      >
        <header class="subscription__head">
          <strong :title="sub.name">{{ sub.name }}</strong>
          <StatusTag :label="statusOf(sub).label" :tone="statusOf(sub).tone" />
          <el-tag v-if="!sub.refreshable" size="small" effect="plain" type="info">
            {{ t('粘贴导入') }}
          </el-tag>
        </header>

        <div class="subscription__meta">
          <button
            type="button"
            class="subscription__nodes"
            @click="emit('show', sub.subscriptionId)"
          >
            <strong>{{ sub.nodeCount }}</strong>
            {{ t('个节点') }}
          </button>
          <span :title="formatDateTime(sub.lastSyncedAt)">
            {{
              sub.lastSyncedAt
                ? t('上次同步 {p0}', { p0: formatRelative(sub.lastSyncedAt) })
                : t('尚未同步')
            }}
          </span>
        </div>

        <el-tooltip v-if="sub.lastError" :content="sub.lastError" placement="top-start">
          <p class="subscription__error">{{ sub.lastError }}</p>
        </el-tooltip>

        <footer class="subscription__actions">
          <el-button
            v-if="sub.refreshable"
            class="subscription__sync"
            size="small"
            :icon="Refresh"
            :loading="busy.has(sub.subscriptionId)"
            @click="emit('sync', sub.subscriptionId)"
          >
            {{ t('同步') }}
          </el-button>
          <el-tooltip :content="t('重命名')">
            <el-button
              text
              circle
              size="small"
              :icon="Edit"
              :disabled="busy.has(sub.subscriptionId)"
              :aria-label="t('重命名')"
              @click="emit('rename', sub)"
            />
          </el-tooltip>
          <el-tooltip :content="t('删除订阅')">
            <el-button
              text
              circle
              size="small"
              type="danger"
              :icon="Delete"
              :disabled="busy.has(sub.subscriptionId)"
              :aria-label="t('删除订阅')"
              @click="emit('remove', sub)"
            />
          </el-tooltip>
        </footer>
      </article>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .subscription-section {
    display: flex;
    flex-direction: column;
    gap: 10px;
    min-width: 0;
  }

  .section-title {
    display: flex;
    align-items: baseline;
    gap: 8px;
    margin: 0;
    font-size: 15px;
    color: var(--kp-text);
  }

  .section-count {
    font-size: 12px;
    font-weight: 400;
    color: var(--kp-text-muted);
  }

  .subscription-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 260px), 1fr));
    gap: 10px;
  }

  .subscription {
    display: flex;
    flex-direction: column;
    gap: 10px;
    min-width: 0;
    padding: 14px 16px 10px;

    &.is-error {
      border-color: color-mix(in srgb, var(--kp-danger) 45%, var(--el-border-color));
    }

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 8px;
      min-width: 0;

      strong {
        overflow: hidden;
        max-width: 100%;
        font-size: 14.5px;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    &__meta {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      justify-content: space-between;
      gap: 4px 12px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__nodes {
      display: inline-flex;
      align-items: baseline;
      gap: 4px;
      padding: 0;
      border: 0;
      font: inherit;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      background: none;
      cursor: pointer;

      strong {
        font-size: 18px;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }

      &:hover,
      &:focus-visible {
        color: var(--kp-primary);

        strong {
          color: var(--kp-primary);
        }
      }
    }

    &__error {
      display: -webkit-box;
      margin: 0;
      overflow: hidden;
      font-size: 12px;
      line-height: 1.5;
      color: var(--kp-danger);
      -webkit-box-orient: vertical;
      -webkit-line-clamp: 2;
    }

    &__actions {
      display: flex;
      align-items: center;
      justify-content: flex-end;
      gap: 4px;
      margin-top: auto;
      padding-top: 8px;
      border-top: 1px solid var(--kp-divider);

      .el-button {
        margin: 0;
      }
    }

    &__sync {
      margin-right: auto !important;
    }
  }
</style>
