<script setup lang="ts">
  /**
   * 新账号路由与限制：各类账号新建时的初始限制。每列一个账号类别、每行一项限制，并排对比；
   * 与内置值不同的取值高亮，并在下面写出内置值。每个账号仍可在自己的设置里单独调整；这里的修改不影响已有账号。
   * 页面不写说明，右上角的「使用说明」链接到控制台手册的对应章节。
   *
   * 后端 PUT 会整体替换配置，所以每次保存都带上所有类别当前已保存的值，只改动被编辑的那一类。
   */
  import { computed, onMounted, ref } from 'vue';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import { EditPen, Odometer, Reading, RefreshLeft } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import { t } from '@/i18n';
  import { docsLink } from '@/utils/docs';
  import { ApiError } from '@/utils/http';
  import {
    allocationDefaultsApi,
    type AllocationCategory,
    type AllocationCategoryDefaults,
    type AllocationDefaults,
    type AllocationPolicy,
  } from '@/api/allocationDefaults';
  import { proxyChannelsApi } from '@/api/proxyChannels';
  import AccountTypeLogo from '@/views/accounts/components/account-form/AccountTypeLogo.vue';
  import AllocationEditDialog from './components/allocation/AllocationEditDialog.vue';
  import {
    CATEGORY_LOGO,
    LIMIT_COLUMNS,
    allocationErrorMessage,
    categoryMeta,
    limitCell,
  } from './components/allocation/allocationMeta';

  const state = ref<'loading' | 'ready' | 'error'>('loading');
  const loadError = ref('');
  const defaults = ref<AllocationDefaults | null>(null);
  const tls = ref({ enabled: false, profiles: [] as string[] });

  const dialogOpen = ref(false);
  const editingCategory = ref<AllocationCategory | null>(null);
  const editing = computed(
    () =>
      defaults.value?.categories.find((item) => item.category === editingCategory.value) ?? null,
  );
  /** 矩阵的行：每项限制一行，每个类别一格 */
  const rows = computed(() =>
    LIMIT_COLUMNS.map((column) => ({
      column,
      cells: (defaults.value?.categories ?? []).map((item) => ({
        item,
        cell: limitCell(column.key, item),
      })),
    })),
  );
  const saving = ref(false);
  const serverError = ref('');
  const resetting = ref<AllocationCategory | null>(null);

  async function load() {
    state.value = 'loading';
    loadError.value = '';
    try {
      const [loaded, catalog] = await Promise.all([
        allocationDefaultsApi.get(),
        // TLS 组件状态只影响可选项，失败时按未启用处理
        proxyChannelsApi.catalog().catch(() => null),
      ]);
      defaults.value = loaded;
      tls.value = { enabled: !!catalog?.tlsEnabled, profiles: catalog?.tlsProfiles ?? [] };
      state.value = 'ready';
    } catch (err) {
      loadError.value = err instanceof ApiError ? err.message : t('服务暂时不可用');
      state.value = 'error';
    }
  }

  function openEdit(item: AllocationCategoryDefaults) {
    editingCategory.value = item.category;
    serverError.value = '';
    dialogOpen.value = true;
  }

  /** 与内置值完全相同的配置没有保存的意义，按「内置默认」处理 */
  function sameAsBuiltIn(policy: AllocationPolicy, builtIn: AllocationPolicy) {
    return (Object.keys(builtIn) as (keyof AllocationPolicy)[]).every(
      (key) => policy[key] === builtIn[key],
    );
  }

  /** PUT 是整体替换：其他类别原样带上各自已保存的值（未配置的为 null） */
  async function commit(category: AllocationCategory, policy: AllocationPolicy | null) {
    if (!defaults.value) return;
    const categories: Partial<Record<AllocationCategory, AllocationPolicy | null>> = {};
    for (const item of defaults.value.categories) categories[item.category] = item.configured;
    categories[category] = policy;
    defaults.value = await allocationDefaultsApi.update(categories);
  }

  async function saveEdited(policy: AllocationPolicy) {
    const item = editing.value;
    if (!item) return;
    saving.value = true;
    serverError.value = '';
    try {
      await commit(item.category, sameAsBuiltIn(policy, item.builtIn) ? null : policy);
      dialogOpen.value = false;
      ElMessage.success(t('已保存，新建的账号将使用这些限制'));
    } catch (err) {
      serverError.value = allocationErrorMessage(err);
    } finally {
      saving.value = false;
    }
  }

  async function restoreBuiltIn(item: AllocationCategoryDefaults) {
    const confirmed = await ElMessageBox.confirm(
      t('将「{p0}」恢复为内置值？之后新建的该类账号使用内置限制，已有账号不受影响。', {
        p0: categoryMeta(item.category).title,
      }),
      t('恢复内置值'),
      { type: 'warning', confirmButtonText: t('恢复'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return;
    resetting.value = item.category;
    try {
      await commit(item.category, null);
      ElMessage.success(t('已恢复内置值'));
    } catch {
      /* 已提示 */
    } finally {
      resetting.value = null;
    }
  }

  onMounted(load);
</script>

<template>
  <PageSection :title="t('路由与限制')" :subtitle="t('运行与安全')" :icon="Odometer">
    <template #actions>
      <el-button
        tag="a"
        :icon="Reading"
        :href="docsLink('CONSOLE_GUIDE.md', '路由与限制')"
        target="_blank"
        rel="noopener noreferrer"
      >
        {{ t('使用说明') }}
      </el-button>
    </template>

    <el-skeleton v-if="state === 'loading'" class="limits-state" :rows="6" animated />

    <el-result
      v-else-if="state === 'error'"
      class="limits-state"
      icon="warning"
      :title="t('设置加载失败')"
      :sub-title="loadError"
    >
      <template #extra>
        <el-button type="primary" @click="load">{{ t('重新加载') }}</el-button>
      </template>
    </el-result>

    <div v-else-if="defaults" class="limits surface-card">
      <table class="matrix" :aria-label="t('各类账号的初始限制')">
        <thead>
          <tr>
            <th class="matrix__corner" scope="col">
              <span>{{ t('新账号的初始值') }}</span>
            </th>
            <th
              v-for="item in defaults.categories"
              :key="item.category"
              scope="col"
              class="matrix__category"
              :class="{ 'is-customized': item.configured }"
            >
              <AccountTypeLogo :type="CATEGORY_LOGO[item.category]" :size="34" />
              <strong>{{ categoryMeta(item.category).title }}</strong>
              <small>{{ categoryMeta(item.category).description }}</small>
              <span class="matrix__badge" :class="{ 'is-on': !!item.configured }">
                {{ item.configured ? t('已自定义') : t('内置值') }}
              </span>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.column.key">
            <th scope="row" class="matrix__label">
              <el-tooltip :content="row.column.tip()" placement="right" :show-after="150">
                <span tabindex="0">{{ row.column.label() }}</span>
              </el-tooltip>
            </th>
            <td
              v-for="{ item, cell } in row.cells"
              :key="item.category"
              :class="{ 'is-customized': item.configured }"
            >
              <span v-if="!cell.applicable" class="matrix__na">—</span>
              <template v-else>
                <span class="matrix__value" :class="{ 'is-changed': cell.changed }">
                  {{ cell.value }}
                </span>
                <small v-if="cell.detail" class="matrix__detail">{{ cell.detail }}</small>
                <small v-if="cell.changed" class="matrix__builtin">
                  {{ t('内置 {p0}', { p0: cell.builtIn }) }}
                </small>
              </template>
            </td>
          </tr>
        </tbody>
        <tfoot>
          <tr>
            <th scope="row" />
            <td
              v-for="item in defaults.categories"
              :key="item.category"
              :class="{ 'is-customized': item.configured }"
            >
              <div class="matrix__actions">
                <el-button size="small" :icon="EditPen" @click="openEdit(item)">
                  {{ t('编辑') }}
                </el-button>
                <el-tooltip v-if="item.configured" :content="t('恢复内置值')" placement="top">
                  <el-button
                    size="small"
                    text
                    circle
                    :icon="RefreshLeft"
                    :aria-label="t('恢复内置值')"
                    :loading="resetting === item.category"
                    :disabled="resetting !== null"
                    @click="restoreBuiltIn(item)"
                  />
                </el-tooltip>
              </div>
            </td>
          </tr>
        </tfoot>
      </table>
    </div>

    <AllocationEditDialog
      v-model="dialogOpen"
      :category="editing"
      :tls-enabled="tls.enabled"
      :tls-profiles="tls.profiles"
      :saving="saving"
      :server-error="serverError"
      @save="saveEdited"
    />
  </PageSection>
</template>

<style scoped lang="scss">
  .limits-state {
    min-height: 320px;
  }

  /* 表格比容器宽时横向滚动，左侧的限制名称列固定 */
  .limits {
    min-width: 0;
    overflow-x: auto;
    padding: 0;
  }

  .matrix {
    width: 100%;
    min-width: 760px;
    border-collapse: separate;
    border-spacing: 0;
    table-layout: fixed;

    th,
    td {
      padding: 12px 14px;
      border-bottom: 1px solid var(--kp-divider);
      text-align: left;
      vertical-align: top;
    }

    tfoot th,
    tfoot td {
      border-bottom: 0;
    }

    .is-customized {
      background: color-mix(in srgb, var(--kp-primary) 5%, transparent);
    }

    &__corner {
      position: sticky;
      left: 0;
      z-index: 1;
      width: 128px;
      vertical-align: bottom !important;
      background: var(--kp-surface-strong);

      span {
        font-size: 12px;
        font-weight: 400;
        color: var(--kp-text-muted);
      }
    }

    &__category {
      padding-top: 16px !important;

      strong {
        display: block;
        margin-top: 10px;
        font-size: 14px;
        color: var(--kp-text);
      }

      small {
        display: block;
        min-height: 34px;
        margin-top: 2px;
        font-size: 12px;
        font-weight: 400;
        line-height: 1.4;
        color: var(--kp-text-muted);
      }
    }

    &__badge {
      display: inline-block;
      margin-top: 8px;
      padding: 1px 8px;
      border-radius: 999px;
      font-size: 11.5px;
      font-weight: 500;
      color: var(--kp-text-muted);
      background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);

      &.is-on {
        color: var(--kp-primary);
        background: var(--kp-primary-soft);
      }
    }

    &__label {
      position: sticky;
      left: 0;
      z-index: 1;
      font-size: 13px;
      font-weight: 500;
      color: var(--kp-text-secondary);
      background: var(--kp-surface-strong);

      span {
        text-decoration: underline dotted color-mix(in srgb, var(--kp-text-muted) 60%, transparent);
        text-underline-offset: 4px;
        cursor: help;
      }
    }

    tfoot th {
      position: sticky;
      left: 0;
      background: var(--kp-surface-strong);
    }

    &__value {
      display: block;
      font-size: 14px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text);

      &.is-changed {
        color: var(--kp-primary);
      }
    }

    &__detail,
    &__builtin {
      display: block;
      margin-top: 2px;
      font-size: 11.5px;
      color: var(--kp-text-muted);
    }

    &__builtin {
      text-decoration: line-through;
      text-decoration-color: color-mix(in srgb, var(--kp-text-muted) 70%, transparent);
    }

    &__na {
      color: var(--kp-text-muted);
    }

    &__actions {
      display: flex;
      align-items: center;
      gap: 4px;

      .el-button {
        margin: 0;
      }
    }
  }
</style>
