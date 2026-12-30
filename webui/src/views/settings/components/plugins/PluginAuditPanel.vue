<script setup lang="ts">
  /**
   * 操作审计：谁在什么时候调用了哪个接口、结果如何。一条记录是一次接口调用：管理员对插件管理接口的调用，
   * 或插件对宿主接口的调用；由宿主在接口处记录，插件不参与。
   *
   * 来源、结果、插件三个筛选由页面保存在地址里（概览和插件列表会直接带着筛选条件跳过来），关键字只在这里。
   */
  import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';
  import { Download, Refresh, Search } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { useAuthStore } from '@/stores/auth';
  import AuditCall from './AuditCall.vue';
  import FilterChips from './FilterChips.vue';
  import { exportJson } from './exportJson';
  import { OUTCOME_FILTERS, auditDays, auditLines } from './pluginMeta';
  import { usePluginAudit } from './usePluginAudit';

  const props = defineProps<{
    plugin: string;
    source: string;
    outcome: string;
    /** 可选的插件：已安装的，以及只在调用统计里出现的（已经移除的） */
    plugins: string[];
    /** 页面上每做完一件事就变一次，审计跟着重读 */
    revision: number;
  }>();
  const emit = defineEmits<{
    filter: [change: { plugin?: string; source?: string; outcome?: string }];
  }>();

  const typed = ref('');
  const keyword = ref('');
  let typing: ReturnType<typeof setTimeout> | undefined;
  watch(typed, (value) => {
    clearTimeout(typing);
    typing = setTimeout(() => (keyword.value = value), 300);
  });
  onBeforeUnmount(() => clearTimeout(typing));

  const {
    rows,
    state,
    error,
    refreshing,
    loadingMore,
    more,
    moreError,
    stale,
    refresh,
    renew,
    loadMore,
  } = usePluginAudit(() => ({
    plugin: props.plugin,
    source: props.source,
    outcome: props.outcome,
    q: keyword.value,
  }));
  watch(
    () => props.revision,
    () => void renew(),
  );

  const days = computed(() => auditDays(auditLines(rows.value)));
  const open = reactive(new Set<string | number>());
  function toggle(key: string | number) {
    if (!open.delete(key)) open.add(key);
  }

  const auth = useAuthStore();
  const names = computed(() => {
    const known = new Map<string, string>();
    for (const row of rows.value) if (row.actorName) known.set(row.actor, row.actorName);
    if (auth.user) known.set(auth.user.userId, auth.user.username);
    return known;
  });

  const filtering = computed(
    () => !!(props.plugin || props.source || props.outcome || typed.value.trim()),
  );
  function clearFilters() {
    typed.value = '';
    emit('filter', { plugin: '', source: '', outcome: '' });
  }

  const sources = computed(() => [
    { value: '', label: t('全部') },
    { value: 'MANAGEMENT', label: t('管理员的调用') },
    { value: 'PLUGIN', label: t('插件的调用') },
    { value: 'LEGACY', label: t('升级前的记录') },
  ]);
</script>

<template>
  <section class="audit" :aria-label="t('操作审计')">
    <div class="audit__bar">
      <FilterChips
        :model-value="source"
        :options="sources"
        :label="t('谁调用的')"
        @update:model-value="emit('filter', { source: $event })"
      />
      <div class="audit__filters">
        <el-select
          class="audit__outcome"
          clearable
          :model-value="outcome"
          :placeholder="t('全部结果')"
          :aria-label="t('结果')"
          @update:model-value="emit('filter', { outcome: $event ?? '' })"
        >
          <el-option
            v-for="option in OUTCOME_FILTERS"
            :key="option.value"
            :value="option.value"
            :label="option.label()"
          />
        </el-select>
        <el-select
          class="audit__plugin"
          clearable
          filterable
          :model-value="plugin"
          :placeholder="t('全部插件')"
          :aria-label="t('筛选插件')"
          @update:model-value="emit('filter', { plugin: $event ?? '' })"
        >
          <el-option v-for="id in plugins" :key="id" :value="id" :label="id" />
        </el-select>
        <el-input
          v-model="typed"
          class="audit__search"
          clearable
          maxlength="100"
          :prefix-icon="Search"
          :placeholder="t('搜索动作、接口或调用方')"
          :aria-label="t('搜索审计')"
        />
        <div class="audit__tools">
          <el-tooltip :content="t('刷新')" placement="top" :trigger-keys="[]">
            <el-button
              :icon="Refresh"
              :loading="refreshing"
              :aria-label="t('刷新审计')"
              @click="refresh"
            />
          </el-tooltip>
          <el-tooltip :content="t('导出已加载的记录')" placement="top" :trigger-keys="[]">
            <el-button
              :icon="Download"
              :disabled="!rows.length"
              :aria-label="t('导出已加载的记录')"
              @click="exportJson('plugin-audit', rows)"
            />
          </el-tooltip>
        </div>
      </div>
    </div>

    <el-alert
      v-if="error && state === 'ready'"
      type="warning"
      show-icon
      :closable="false"
      :title="error"
    />

    <el-skeleton v-if="state === 'loading'" :rows="6" animated />
    <el-result v-else-if="state === 'error'" icon="warning" :title="t('审计加载失败')" :sub-title="error">
      <template #extra>
        <el-button type="primary" :loading="refreshing" @click="refresh">
          {{ t('重新加载') }}
        </el-button>
      </template>
    </el-result>

    <div
      v-else
      class="audit__list surface-card"
      :class="{ 'is-stale': stale }"
      :aria-busy="refreshing"
    >
      <section v-for="day in days" :key="day.day">
        <h3>{{ day.label }}</h3>
        <ol>
          <AuditCall
            v-for="line in day.lines"
            :key="line.key"
            :line="line"
            :open="open.has(line.key)"
            :names="names"
            @toggle="toggle(line.key)"
          />
        </ol>
      </section>
      <div v-if="!rows.length" class="audit__empty">
        <span>{{ filtering ? t('没有符合条件的记录') : t('还没有接口调用') }}</span>
        <el-button v-if="filtering" link type="primary" @click="clearFilters">
          {{ t('清除筛选') }}
        </el-button>
      </div>
      <div v-if="more" class="audit__more">
        <span v-if="moreError" role="alert">{{ t('这一次没读到：{p0}', { p0: moreError }) }}</span>
        <el-button :loading="loadingMore" :disabled="refreshing" @click="loadMore">
          {{ t('加载更早记录') }}
        </el-button>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .audit {
    container: plugin-audit / inline-size;
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;

    &__bar {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    &__filters {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }

    &__tools {
      display: flex;
      gap: 8px;
      margin-left: auto;

      .el-button {
        margin: 0;
      }
    }

    &__outcome {
      flex: 0 1 132px;
      min-width: 112px;
    }

    &__plugin {
      flex: 0 1 180px;
      min-width: 130px;
    }

    &__search {
      flex: 1 1 160px;
      min-width: 0;
    }

    &__list {
      min-width: 0;
      overflow: hidden;
      transition: opacity 0.16s ease;

      &.is-stale {
        opacity: 0.5;
      }

      h3 {
        margin: 0;
        padding: 9px 18px;
        border-bottom: 1px solid var(--kp-divider);
        font-size: 12px;
        font-weight: 600;
        color: var(--kp-text-secondary);
        background: color-mix(in srgb, var(--kp-text-muted) 7%, transparent);
      }

      section + section h3 {
        border-top: 1px solid var(--kp-divider);
      }

      ol {
        margin: 0;
        padding: 0;
        list-style: none;
      }
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 4px;
      padding: 40px 16px;
      font-size: 13px;
      color: var(--kp-text-muted);
    }

    &__more {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: center;
      gap: 6px 14px;
      padding: 12px;
      border-top: 1px solid var(--kp-divider);

      span {
        font-size: 12.5px;
        color: var(--el-color-warning);
        overflow-wrap: anywhere;
      }
    }
  }

  @container plugin-audit (max-width: 560px) {
    .audit__outcome,
    .audit__plugin {
      flex: 1 1 120px;
    }
  }
</style>
