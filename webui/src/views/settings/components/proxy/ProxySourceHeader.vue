<script setup lang="ts">
  /**
   * 节点列表上方的来源标题：选中订阅时是订阅的名称、状态、上次同步、同步失败的原因，以及同步、重命名、删除；
   * 选中「全部」或「手动添加」时只有标题和节点数，「手动添加」另有添加节点。
   */
  import { computed } from 'vue';
  import { Delete, Edit, Plus, Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import StatusTag from '@/components/StatusTag.vue';
  import type { ProxySubscription } from '@/api/proxyChannels';
  import { formatDateTime } from '@/utils/format';
  import { MANUAL_SOURCE, formatRelative } from './helpers';

  const props = defineProps<{
    source: string;
    subscription: ProxySubscription | null;
    count: number;
    busy: Set<string>;
  }>();
  const emit = defineEmits<{
    sync: [id: string];
    rename: [subscription: ProxySubscription];
    remove: [subscription: ProxySubscription];
    'add-node': [];
  }>();

  const title = computed(() => {
    if (props.subscription) return props.subscription.name;
    return props.source === MANUAL_SOURCE ? t('手动添加') : t('全部节点');
  });

  const status = computed(() => {
    const sub = props.subscription;
    if (!sub) return null;
    if (sub.status === 'ACTIVE') return { label: t('正常'), tone: 'success' as const };
    if (sub.status === 'ERROR') return { label: t('同步失败'), tone: 'danger' as const };
    return { label: t('待同步'), tone: 'info' as const };
  });
</script>

<template>
  <header class="source-head">
    <div class="source-head__title">
      <h3>{{ title }}</h3>
      <span class="source-head__count">{{ t('{p0} 个节点', { p0: count }) }}</span>
      <StatusTag v-if="status" :label="status.label" :tone="status.tone" />
      <el-tag
        v-if="subscription && !subscription.refreshable"
        size="small"
        effect="plain"
        type="info"
      >
        {{ t('粘贴导入') }}
      </el-tag>
      <span
        v-if="subscription"
        class="source-head__meta"
        :title="formatDateTime(subscription.lastSyncedAt)"
      >
        {{
          subscription.lastSyncedAt
            ? t('上次同步 {p0}', { p0: formatRelative(subscription.lastSyncedAt) })
            : t('尚未同步')
        }}
      </span>
    </div>

    <div class="source-head__actions">
      <template v-if="subscription">
        <el-button
          v-if="subscription.refreshable"
          :icon="Refresh"
          :loading="busy.has(subscription.subscriptionId)"
          @click="emit('sync', subscription.subscriptionId)"
        >
          {{ t('同步') }}
        </el-button>
        <el-tooltip :content="t('重命名')" placement="top">
          <el-button
            :icon="Edit"
            :disabled="busy.has(subscription.subscriptionId)"
            :aria-label="t('重命名')"
            @click="emit('rename', subscription)"
          />
        </el-tooltip>
        <el-tooltip :content="t('删除订阅')" placement="top">
          <el-button
            :icon="Delete"
            :disabled="busy.has(subscription.subscriptionId)"
            :aria-label="t('删除订阅')"
            @click="emit('remove', subscription)"
          />
        </el-tooltip>
      </template>
      <el-button v-else-if="source === MANUAL_SOURCE" :icon="Plus" @click="emit('add-node')">
        {{ t('添加节点') }}
      </el-button>
    </div>

    <p v-if="subscription?.lastError" class="source-head__error" role="status">
      {{ subscription.lastError }}
    </p>
  </header>
</template>

<style scoped lang="scss">
  .source-head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 8px 16px;

    &__title {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 10px;
      min-width: 0;

      h3 {
        margin: 0;
        overflow: hidden;
        max-width: 100%;
        font-size: 16px;
        font-weight: 600;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    &__count,
    &__meta {
      font-size: 12.5px;
      color: var(--kp-text-muted);
    }

    &__actions {
      display: flex;
      align-items: center;
      gap: 8px;

      .el-button {
        margin: 0;
      }
    }

    &__error {
      flex-basis: 100%;
      margin: 0;
      padding: 8px 12px;
      border-radius: 8px;
      font-size: 12.5px;
      line-height: 1.5;
      color: var(--el-color-danger);
      background: color-mix(in srgb, var(--kp-danger) 8%, transparent);
      overflow-wrap: anywhere;
    }
  }
</style>
