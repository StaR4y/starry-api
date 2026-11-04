<script setup lang="ts">
  /**
   * 一个来源的代理节点：按状态、关键字和线路筛选，勾选后批量测试出口，逐行启停、测试、重命名、删除。
   * 来源由左侧导航决定（传入 source）；数据与变更由页面负责，这里只维护筛选、选择和分页，并发出事件。
   */
  import { computed, reactive, ref, watch } from 'vue';
  import {
    Connection,
    Delete,
    Edit,
    Loading,
    MoreFilled,
    Search,
    User,
  } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { ProxyChannel } from '@/api/proxyChannels';
  import { formatDateTime } from '@/utils/format';
  import {
    MANUAL_SOURCE,
    canTest,
    formatRelative,
    nodeStatus,
    probeView,
    routeLabel,
    type StatusGroup,
  } from './helpers';

  const props = defineProps<{
    channels: ProxyChannel[];
    /** '' 全部，MANUAL_SOURCE 手动添加，其余为订阅 ID */
    source: string;
    mihomoEnabled: boolean;
    /** 正在测试 / 正在变更的节点 */
    testing: Set<string>;
    busy: Set<string>;
    batch: { running: boolean; total: number; done: number };
  }>();
  const emit = defineEmits<{
    test: [ids: string[]];
    cancel: [];
    toggle: [node: ProxyChannel, enabled: boolean];
    rename: [node: ProxyChannel];
    remove: [node: ProxyChannel];
    accounts: [node: ProxyChannel];
  }>();

  const filters = reactive({ keyword: '', route: '', status: '' as '' | StatusGroup });
  const page = ref(1);
  const pageSize = ref(20);
  const selected = ref(new Set<string>());

  const STATUS_GROUPS: { value: StatusGroup; label: () => string }[] = [
    { value: 'active', label: () => t('可用') },
    { value: 'pending', label: () => t('待加载') },
    { value: 'abnormal', label: () => t('异常') },
    { value: 'disabled', label: () => t('已停用') },
  ];

  function inSource(node: ProxyChannel) {
    if (!props.source) return true;
    if (props.source === MANUAL_SOURCE) return !node.subscriptionId;
    return node.subscriptionId === props.source;
  }

  function matchesKeyword(node: ProxyChannel, keyword: string) {
    if (!keyword) return true;
    return [node.name, node.protocol, node.subscriptionName, node.lastTestExitIp].some((field) =>
      (field ?? '').toLowerCase().includes(keyword),
    );
  }

  /** 来源、线路和关键字筛过的节点；状态在它之上再筛，状态标签的数字也按它数 */
  const scoped = computed(() => {
    const keyword = filters.keyword.trim().toLowerCase();
    return props.channels.filter(
      (node) =>
        inSource(node) &&
        (!filters.route || node.route === filters.route) &&
        matchesKeyword(node, keyword),
    );
  });
  const statusCounts = computed(() => {
    const counts: Record<string, number> = { all: scoped.value.length };
    for (const node of scoped.value) {
      const group = nodeStatus(node, props.mihomoEnabled).group;
      counts[group] = (counts[group] ?? 0) + 1;
    }
    return counts;
  });
  const filtered = computed(() =>
    filters.status
      ? scoped.value.filter(
          (node) => nodeStatus(node, props.mihomoEnabled).group === filters.status,
        )
      : scoped.value,
  );
  const paged = computed(() =>
    filtered.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
  );
  const filtering = computed(() => !!(filters.keyword.trim() || filters.route || filters.status));

  watch([filtered, pageSize], () => {
    const last = Math.max(1, Math.ceil(filtered.value.length / pageSize.value));
    if (page.value > last) page.value = last;
  });
  // 筛选或来源变化后，被隐藏的行不应继续处于选中状态
  watch(
    [() => filters.keyword, () => filters.route, () => filters.status, () => props.source],
    () => {
      page.value = 1;
      selected.value = new Set();
    },
  );

  /* ---------- 选择与批量测试 ---------- */

  /** 选中项以最新的目录数据为准（目录刷新后节点可能已被删除） */
  const selectedNodes = computed(() =>
    filtered.value.filter((node) => selected.value.has(node.channelId)),
  );
  const pageAllSelected = computed(
    () => paged.value.length > 0 && paged.value.every((node) => selected.value.has(node.channelId)),
  );
  const pageSomeSelected = computed(
    () => !pageAllSelected.value && paged.value.some((node) => selected.value.has(node.channelId)),
  );

  function toggleRow(id: string, value: boolean) {
    const next = new Set(selected.value);
    if (value) next.add(id);
    else next.delete(id);
    selected.value = next;
  }

  function togglePage(value: boolean) {
    const next = new Set(selected.value);
    for (const node of paged.value) {
      if (value) next.add(node.channelId);
      else next.delete(node.channelId);
    }
    selected.value = next;
  }

  const scope = computed(() => (selectedNodes.value.length ? selectedNodes.value : filtered.value));
  const testTargets = computed(() =>
    scope.value.filter((node) => canTest(node, props.mihomoEnabled)).map((node) => node.channelId),
  );
  const skipped = computed(() => scope.value.length - testTargets.value.length);
  const progress = computed(() =>
    props.batch.total ? Math.round((props.batch.done / props.batch.total) * 100) : 0,
  );

  function setStatus(value: '' | StatusGroup) {
    filters.status = filters.status === value ? '' : value;
  }

  function clearFilters() {
    Object.assign(filters, { keyword: '', route: '', status: '' });
  }

  /* ---------- 一行的显示 ---------- */

  /** 延迟的快慢：300 毫秒以内算快，800 毫秒以上算慢 */
  function latencyTone(ms: number | null): 'fast' | 'ok' | 'slow' | '' {
    if (ms === null) return '';
    if (ms < 300) return 'fast';
    return ms < 800 ? 'ok' : 'slow';
  }

  function onCommand(node: ProxyChannel, command: string) {
    if (command === 'rename') emit('rename', node);
    else if (command === 'remove') emit('remove', node);
    else if (command === 'accounts') emit('accounts', node);
  }
</script>

<template>
  <section class="nodes">
    <div class="nodes__toolbar">
      <div class="nodes__chips" role="group" :aria-label="t('状态')">
        <button
          type="button"
          class="status-chip"
          :class="{ 'is-selected': !filters.status }"
          @click="filters.status = ''"
        >
          {{ t('全部') }}
          <span>{{ statusCounts.all }}</span>
        </button>
        <button
          v-for="group in STATUS_GROUPS"
          :key="group.value"
          type="button"
          class="status-chip"
          :class="[`group-${group.value}`, { 'is-selected': filters.status === group.value }]"
          :disabled="!statusCounts[group.value] && filters.status !== group.value"
          @click="setStatus(group.value)"
        >
          <i />{{ group.label() }}
          <span>{{ statusCounts[group.value] ?? 0 }}</span>
        </button>
      </div>
      <div class="nodes__filters">
        <el-input
          v-model="filters.keyword"
          class="nodes__search"
          :prefix-icon="Search"
          :placeholder="t('搜索名称、协议或出口 IP')"
          clearable
        />
        <el-select
          v-model="filters.route"
          class="nodes__route"
          :placeholder="t('全部线路')"
          :aria-label="t('线路')"
          clearable
        >
          <el-option :label="routeLabel('DIRECT_PROXY')" value="DIRECT_PROXY" />
          <el-option :label="routeLabel('MIHOMO')" value="MIHOMO" />
        </el-select>
        <el-tooltip
          :content="t('另有 {p0} 个节点当前无法测试，将被跳过', { p0: skipped })"
          :disabled="skipped === 0"
          placement="top"
        >
          <span>
            <el-button
              :icon="Connection"
              :disabled="batch.running || testTargets.length === 0"
              @click="emit('test', testTargets)"
            >
              {{
                selectedNodes.length
                  ? t('测试所选（{p0}）', { p0: testTargets.length })
                  : t('测试全部（{p0}）', { p0: testTargets.length })
              }}
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <div v-if="batch.running && batch.total > 1" class="nodes__progress" role="status">
      <el-progress :percentage="progress" :stroke-width="6" :show-text="false" />
      <span>{{ t('正在测试 {p0} / {p1}', { p0: batch.done, p1: batch.total }) }}</span>
      <el-button link type="primary" @click="emit('cancel')">{{ t('停止') }}</el-button>
    </div>

    <div class="nodes__list surface-card" role="table" :aria-label="t('代理节点')">
      <div v-if="paged.length" class="node-row node-row--head" role="row">
        <span role="columnheader">
          <el-checkbox
            :model-value="pageAllSelected"
            :indeterminate="pageSomeSelected"
            :aria-label="t('选择本页的节点')"
            @update:model-value="togglePage(Boolean($event))"
          />
        </span>
        <span role="columnheader">{{ t('节点') }}</span>
        <span role="columnheader">{{ t('状态') }}</span>
        <span role="columnheader">{{ t('出口测试') }}</span>
        <span role="columnheader" class="is-center">{{ t('账号') }}</span>
        <span role="columnheader" class="is-center">{{ t('启用') }}</span>
        <span role="columnheader" class="sr-only">{{ t('操作') }}</span>
      </div>

      <div
        v-for="node in paged"
        :key="node.channelId"
        class="node-row"
        :class="{
          'is-off': !node.enabled,
          'is-selected': selected.has(node.channelId),
        }"
        role="row"
      >
        <span class="node-row__check" role="cell">
          <el-checkbox
            :model-value="selected.has(node.channelId)"
            :aria-label="t('选择节点 {p0}', { p0: node.name })"
            @update:model-value="toggleRow(node.channelId, Boolean($event))"
          />
        </span>

        <span class="node-row__identity" role="cell">
          <strong :title="node.name">{{ node.name }}</strong>
          <span class="node-row__meta">
            <code>{{ node.protocol }}</code>
            <span
              class="route-chip"
              :class="
                node.route === 'DIRECT_PROXY' ? 'is-direct' : mihomoEnabled ? '' : 'is-warning'
              "
            >
              {{ routeLabel(node.route) }}
            </span>
            <span v-if="!source">{{ node.subscriptionName || t('手动添加') }}</span>
          </span>
        </span>

        <span class="node-row__status" role="cell">
          <el-tooltip
            v-for="status in [nodeStatus(node, mihomoEnabled)]"
            :key="status.key"
            :content="status.hint"
            :disabled="!status.hint"
            placement="top"
            :show-after="200"
          >
            <span class="status-dot" :class="`tone-${status.tone}`" tabindex="0">
              <i />{{ status.label }}
            </span>
          </el-tooltip>
        </span>

        <span class="node-row__probe" role="cell">
          <span v-if="testing.has(node.channelId)" class="probe is-testing">
            <el-icon class="is-loading"><Loading /></el-icon>{{ t('测试中…') }}
          </span>
          <template v-else>
            <template v-for="view in [probeView(node)]" :key="view.state">
              <span v-if="view.state === 'never'" class="probe is-never">{{ t('未测试') }}</span>
              <span v-else-if="view.state === 'success'" class="probe">
                <span class="probe__line">
                  <code class="probe__ip">{{ view.exitIp }}</code>
                  <span
                    v-if="view.latencyMs !== null"
                    class="probe__latency"
                    :class="`is-${latencyTone(view.latencyMs)}`"
                  >
                    {{ view.latencyMs }} ms
                  </span>
                </span>
                <small :title="formatDateTime(view.at)">{{ formatRelative(view.at) }}</small>
              </span>
              <el-tooltip v-else placement="top" :show-after="200">
                <template #content>
                  <div class="probe-tip">{{ view.message }}</div>
                  <div class="probe-tip probe-tip--time">{{ formatDateTime(view.at) }}</div>
                </template>
                <span class="probe is-failed" tabindex="0">
                  <span class="probe__line">{{ t('测试失败') }}</span>
                  <small>{{ view.message }}</small>
                </span>
              </el-tooltip>
            </template>
          </template>
        </span>

        <span class="node-row__accounts" role="cell">
          <button
            v-if="node.boundAccounts > 0"
            type="button"
            class="accounts-link"
            :title="t('查看绑定的账号')"
            @click="emit('accounts', node)"
          >
            <el-icon><User /></el-icon>{{ node.boundAccounts }}
          </button>
          <span v-else class="node-row__zero">0</span>
        </span>

        <span class="node-row__switch" role="cell">
          <el-switch
            :model-value="node.enabled"
            :loading="busy.has(node.channelId)"
            :aria-label="t('启用')"
            @change="emit('toggle', node, Boolean($event))"
          />
        </span>

        <span class="node-row__actions" role="cell">
          <el-tooltip
            :content="canTest(node, mihomoEnabled) ? t('测试出口') : t('当前状态下无法测试')"
            placement="top"
          >
            <span>
              <el-button
                text
                circle
                :icon="Connection"
                :disabled="
                  !canTest(node, mihomoEnabled) || testing.has(node.channelId) || batch.running
                "
                :aria-label="t('测试出口')"
                @click="emit('test', [node.channelId])"
              />
            </span>
          </el-tooltip>
          <el-dropdown trigger="click" @command="onCommand(node, $event)">
            <el-button
              text
              circle
              :icon="MoreFilled"
              :disabled="busy.has(node.channelId)"
              :aria-label="t('更多操作')"
            />
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="rename" :icon="Edit">{{ t('重命名') }}</el-dropdown-item>
                <el-dropdown-item v-if="node.boundAccounts > 0" command="accounts" :icon="User">
                  {{ t('查看绑定的账号') }}
                </el-dropdown-item>
                <el-dropdown-item command="remove" :icon="Delete" divided class="node-danger">
                  {{ t('删除') }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </span>
      </div>

      <div v-if="!paged.length" class="nodes__empty">
        <span>{{ filtering ? t('没有符合条件的节点') : t('这里还没有节点') }}</span>
        <el-button v-if="filtering" link type="primary" @click="clearFilters">
          {{ t('清除筛选') }}
        </el-button>
      </div>
    </div>

    <el-pagination
      v-if="filtered.length > 20"
      v-model:current-page="page"
      v-model:page-size="pageSize"
      class="nodes__pagination"
      background
      small
      layout="total, sizes, prev, pager, next"
      :page-sizes="[20, 50, 100]"
      :total="filtered.length"
      :pager-count="5"
    />
  </section>
</template>

<style scoped lang="scss">
  .nodes {
    container: proxy-nodes / inline-size;
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;

    &__toolbar {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    &__chips {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    &__filters {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;

      .el-button {
        margin: 0;
      }
    }

    &__search {
      flex: 1 1 200px;
      min-width: 0;
    }

    &__route {
      flex: 0 1 140px;
      min-width: 120px;
    }

    &__progress {
      display: flex;
      align-items: center;
      gap: 12px;
      font-size: 12px;
      color: var(--kp-text-secondary);
      white-space: nowrap;

      .el-progress {
        flex: 1;
        min-width: 0;
      }
    }

    &__list {
      min-width: 0;
      padding: 2px 0;
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 4px;
      padding: 32px 16px;
      font-size: 13px;
      color: var(--kp-text-muted);
    }

    &__pagination {
      justify-content: flex-end;
      flex-wrap: wrap;
    }
  }

  .status-chip {
    --chip-dot: var(--kp-text-muted);

    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 28px;
    padding: 0 12px;
    border: 1px solid var(--el-border-color);
    border-radius: 999px;
    font: inherit;
    font-size: 12.5px;
    color: var(--kp-text-secondary);
    background: var(--kp-surface);
    cursor: pointer;
    transition:
      color 0.16s ease,
      border-color 0.16s ease,
      background-color 0.16s ease;

    i {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--chip-dot);
    }

    span {
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &:hover:not(:disabled) {
      color: var(--kp-text);
      border-color: color-mix(in srgb, var(--kp-primary) 45%, var(--el-border-color));
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 2px;
    }

    &.is-selected {
      font-weight: 600;
      color: var(--kp-primary);
      border-color: var(--kp-primary);
      background: var(--kp-primary-soft);

      span {
        color: inherit;
      }
    }

    &:disabled {
      cursor: default;
      opacity: 0.5;
    }

    &.group-active {
      --chip-dot: var(--kp-success);
    }

    &.group-pending {
      --chip-dot: var(--el-color-info);
    }

    &.group-abnormal {
      --chip-dot: var(--kp-danger);
    }
  }

  .node-row {
    display: grid;
    grid-template-columns: 28px minmax(0, 1.5fr) 104px minmax(150px, 1.1fr) 56px 56px 76px;
    align-items: center;
    column-gap: 12px;
    min-height: 60px;
    padding: 8px 14px;
    border-top: 1px solid var(--kp-divider);
    transition: background-color 0.16s ease;

    &:hover {
      background: color-mix(in srgb, var(--kp-primary) 3%, transparent);
    }

    &.is-selected {
      background: color-mix(in srgb, var(--kp-primary) 6%, transparent);
    }

    &.is-off &__identity,
    &.is-off &__probe {
      opacity: 0.55;
    }

    &--head {
      min-height: 40px;
      border-top: 0;
      font-size: 12px;
      color: var(--kp-text-muted);

      &:hover {
        background: none;
      }

      .is-center {
        text-align: center;
      }
    }

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__identity {
      display: flex;
      flex-direction: column;
      gap: 3px;
      min-width: 0;

      strong {
        overflow: hidden;
        font-size: 14px;
        font-weight: 600;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    &__meta {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 2px 8px;
      font-size: 12px;
      color: var(--kp-text-muted);

      code {
        font-family: var(
          --el-font-family-monospace,
          ui-monospace,
          SFMono-Regular,
          Menlo,
          monospace
        );
        font-size: 11.5px;
        color: var(--kp-text-secondary);
      }
    }

    &__accounts,
    &__switch {
      display: flex;
      justify-content: center;
    }

    &__zero {
      font-size: 13px;
      color: var(--kp-text-muted);
    }

    &__actions {
      display: flex;
      justify-content: flex-end;
      gap: 2px;

      .el-button {
        margin: 0;
      }
    }
  }

  .node-row--head + .node-row {
    border-top: 1px solid var(--kp-divider);
  }

  .route-chip {
    padding: 0 6px;
    border-radius: 4px;
    font-size: 11.5px;
    line-height: 18px;
    color: var(--kp-text-secondary);
    background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);

    &.is-direct {
      color: color-mix(in srgb, var(--kp-success) 75%, var(--kp-text));
      background: color-mix(in srgb, var(--kp-success) 14%, transparent);
    }

    &.is-warning {
      color: color-mix(in srgb, var(--kp-warning) 80%, var(--kp-text));
      background: color-mix(in srgb, var(--kp-warning) 16%, transparent);
    }
  }

  .status-dot {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    font-size: 13px;
    color: var(--kp-text-secondary);
    white-space: nowrap;
    cursor: default;

    i {
      flex: 0 0 auto;
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: var(--kp-text-muted);
    }

    &.tone-success i {
      background: var(--kp-success);
      box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 18%, transparent);
    }

    &.tone-warning {
      color: var(--el-color-warning);

      i {
        background: var(--kp-warning);
      }
    }

    &.tone-danger {
      color: var(--el-color-danger);

      i {
        background: var(--kp-danger);
      }
    }
  }

  .probe {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    font-size: 13px;

    small {
      overflow: hidden;
      font-size: 11.5px;
      color: var(--kp-text-muted);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__line {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 4px 8px;
    }

    &__ip {
      font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
      font-size: 12.5px;
      color: var(--kp-text);
    }

    &__latency {
      padding: 0 6px;
      border-radius: 999px;
      font-size: 11.5px;
      line-height: 18px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);

      &.is-fast {
        color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-success) 14%, transparent);
      }

      &.is-ok {
        color: color-mix(in srgb, var(--kp-warning) 85%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-warning) 16%, transparent);
      }

      &.is-slow {
        color: var(--el-color-danger);
        background: color-mix(in srgb, var(--kp-danger) 12%, transparent);
      }
    }

    &.is-never {
      color: var(--kp-text-muted);
    }

    &.is-testing {
      flex-direction: row;
      align-items: center;
      gap: 6px;
      color: var(--kp-text-secondary);
    }

    &.is-failed {
      cursor: help;

      .probe__line {
        color: var(--el-color-danger);
      }
    }
  }

  .probe-tip {
    max-width: 320px;
    line-height: 1.5;

    &--time {
      margin-top: 4px;
      opacity: 0.75;
    }
  }

  .accounts-link {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 2px 8px;
    border: 0;
    border-radius: 999px;
    font: inherit;
    font-size: 13px;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    color: var(--kp-primary);
    background: var(--kp-primary-soft);
    cursor: pointer;

    &:hover,
    &:focus-visible {
      background: color-mix(in srgb, var(--kp-primary) 24%, transparent);
    }
  }

  :deep(.node-danger) {
    color: var(--el-color-danger);
  }

  .sr-only {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip: rect(0 0 0 0);
    white-space: nowrap;
  }

  /* 列表放不下时（约 760px）：每个节点一张小卡片 */
  @container proxy-nodes (max-width: 760px) {
    .node-row {
      grid-template-columns: 28px minmax(0, 1fr) auto auto;
      grid-template-areas:
        'check identity identity actions'
        '. status probe probe'
        '. accounts switch switch';
      row-gap: 8px;
      align-items: start;
      padding: 12px 14px;

      &--head {
        display: none;
      }

      &__check {
        grid-area: check;
      }

      &__identity {
        grid-area: identity;
      }

      &__status {
        grid-area: status;
      }

      &__probe {
        grid-area: probe;
      }

      &__accounts {
        grid-area: accounts;
        justify-content: flex-start;
      }

      &__switch {
        grid-area: switch;
        justify-content: flex-end;
      }

      &__actions {
        grid-area: actions;
      }
    }
  }
</style>
