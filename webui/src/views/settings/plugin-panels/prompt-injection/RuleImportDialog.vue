<script setup lang="ts">
  /**
   * 导入规则：先把文件读成计划（哪些能导入、哪些有问题、哪些和现有规则 id 冲突），让管理员选冲突怎么办，
   * 确定后才逐条保存。这里只给出选择，真正的保存由规则页做。
   */
  import { computed, ref, watch } from 'vue';
  import { t } from '@/i18n';
  import type { ImportPlan } from './promptInjectionMeta';
  import { placementLabel } from './promptInjectionMeta';

  export type ConflictPolicy = 'overwrite' | 'copy' | 'skip';

  const props = defineProps<{
    modelValue: boolean;
    plan: ImportPlan | null;
    /** 现有规则的 id */
    existingIds: string[];
    /** 现有模板的 id */
    templateIds: string[];
    /** 还能再加几条规则 */
    room: number;
    importing: boolean;
  }>();
  const emit = defineEmits<{
    'update:modelValue': [visible: boolean];
    confirm: [policy: ConflictPolicy, enable: boolean];
  }>();

  const policy = ref<ConflictPolicy>('copy');
  /** 导入后是否按文件里写的启停状态生效；默认都先停用，看过再开 */
  const enable = ref(false);
  watch(
    () => props.modelValue,
    (open) => {
      if (open) {
        policy.value = 'copy';
        enable.value = false;
      }
    },
  );

  interface Row {
    index: number;
    name: string;
    place: string;
    status: 'new' | 'conflict' | 'invalid';
    note: string;
  }

  const rows = computed<Row[]>(() =>
    (props.plan?.rules ?? []).map((item, index) => {
      const problem = Object.values(item.problems)[0];
      const conflict = !!item.rule.id && props.existingIds.includes(item.rule.id);
      return {
        index,
        name: item.rule.name || t('（未命名）'),
        place: placementLabel(item.rule.place, item.rule.mode),
        status: problem ? 'invalid' : conflict ? 'conflict' : 'new',
        note: problem ?? '',
      };
    }),
  );
  const conflicts = computed(() => rows.value.filter((row) => row.status === 'conflict').length);
  const invalid = computed(() => rows.value.filter((row) => row.status === 'invalid').length);
  /** 按当前选择会新增的规则数；覆盖不占名额 */
  const additions = computed(() => {
    const fresh = rows.value.filter((row) => row.status === 'new').length;
    return fresh + (policy.value === 'copy' ? conflicts.value : 0);
  });
  const importable = computed(
    () =>
      rows.value.filter((row) => row.status === 'new').length +
      (policy.value === 'skip' ? 0 : conflicts.value),
  );
  const overRoom = computed(() => additions.value > props.room);
  const newTemplates = computed(
    () =>
      (props.plan?.templates ?? []).filter((item) => !props.templateIds.includes(item.id)).length,
  );

  function statusLabel(row: Row) {
    if (row.status === 'invalid') return t('有问题');
    if (row.status === 'conflict') return t('id 已存在');
    return t('新规则');
  }
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    append-to-body
    :title="t('导入规则')"
    width="min(600px, 94vw)"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-if="plan" class="import">
      <el-alert
        v-for="(error, index) in plan.errors"
        :key="index"
        type="warning"
        show-icon
        :closable="false"
        :title="error"
      />

      <p class="import__summary">
        {{
          t('文件里有 {p0} 条规则、{p1} 个模板。', {
            p0: plan.rules.length,
            p1: plan.templates.length,
          })
        }}
        <template v-if="newTemplates > 0">
          {{
            t('其中 {p0} 个模板现在还没有，会一并导入；已有的沿用现有版本。', { p0: newTemplates })
          }}
        </template>
      </p>

      <ul class="import__rows">
        <li v-for="row in rows" :key="row.index" class="import__row" :class="`is-${row.status}`">
          <div class="import__name">
            <strong :title="row.name">{{ row.name }}</strong>
            <small>{{ row.place }}</small>
          </div>
          <span class="import__status" :title="row.note || undefined">{{ statusLabel(row) }}</span>
          <p v-if="row.note" class="import__note">{{ row.note }}</p>
        </li>
      </ul>

      <div v-if="conflicts > 0" class="import__policy">
        <p>{{ t('有 {p0} 条规则的 id 和现有的相同，怎么处理？', { p0: conflicts }) }}</p>
        <el-radio-group v-model="policy">
          <el-radio-button value="copy">{{ t('另存为新规则') }}</el-radio-button>
          <el-radio-button value="overwrite">{{ t('覆盖现有规则') }}</el-radio-button>
          <el-radio-button value="skip">{{ t('跳过') }}</el-radio-button>
        </el-radio-group>
      </div>

      <div class="import__enable">
        <el-checkbox v-model="enable">{{ t('导入后立即启用') }}</el-checkbox>
        <small>{{
          t(
            '不勾选时全部先停用，检查过再逐条启用。导入的文字会注入到所有匹配的请求里，先看一眼再打开更稳妥。',
          )
        }}</small>
      </div>

      <el-alert
        v-if="invalid > 0"
        type="info"
        show-icon
        :closable="false"
        :title="t('有问题的 {p0} 条不会导入。', { p0: invalid })"
      />
      <el-alert
        v-if="overRoom"
        type="error"
        show-icon
        :closable="false"
        :title="
          t('规则数会超过上限：还能再加 {p0} 条，这次要新增 {p1} 条。', { p0: room, p1: additions })
        "
      />
    </div>

    <template #footer>
      <el-button :disabled="importing" @click="emit('update:modelValue', false)">
        {{ t('取消') }}
      </el-button>
      <el-button
        type="primary"
        :loading="importing"
        :disabled="importable === 0 || overRoom"
        @click="emit('confirm', policy, enable)"
      >
        {{ t('导入 {p0} 条', { p0: importable }) }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .import {
    display: flex;
    flex-direction: column;
    gap: 12px;

    &__enable {
      display: flex;
      flex-direction: column;
      gap: 2px;

      small {
        margin-left: 24px;
        font-size: 12px;
        line-height: 1.5;
        color: var(--kp-text-muted);
      }
    }

    &__summary {
      margin: 0;
      font-size: 13px;
      line-height: 1.6;
      color: var(--kp-text-secondary);
    }

    &__rows {
      display: flex;
      flex-direction: column;
      margin: 0;
      padding: 0;
      overflow: hidden;
      list-style: none;
      border: 1px solid var(--el-border-color);
      border-radius: 8px;
      max-height: 280px;
      overflow-y: auto;
    }

    &__row {
      display: grid;
      grid-template-columns: minmax(0, 1fr) auto;
      align-items: center;
      gap: 2px 12px;
      padding: 9px 14px;

      & + & {
        border-top: 1px solid var(--kp-divider);
      }

      &.is-invalid {
        background: color-mix(in srgb, var(--kp-danger) 6%, transparent);
      }
    }

    &__name {
      display: flex;
      flex-direction: column;
      min-width: 0;

      strong {
        overflow: hidden;
        font-size: 13.5px;
        font-weight: 600;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      small {
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__status {
      padding: 2px 9px;
      border-radius: 999px;
      font-size: 12px;
      color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
      background: color-mix(in srgb, var(--kp-success) 14%, transparent);

      .is-conflict & {
        color: var(--el-color-warning);
        background: color-mix(in srgb, var(--kp-warning) 14%, transparent);
      }

      .is-invalid & {
        color: var(--el-color-danger);
        background: color-mix(in srgb, var(--kp-danger) 12%, transparent);
      }
    }

    &__note {
      grid-column: 1 / -1;
      margin: 0;
      font-size: 12px;
      color: var(--el-color-danger);
    }

    &__policy {
      display: flex;
      flex-direction: column;
      gap: 8px;

      p {
        margin: 0;
        font-size: 13px;
        color: var(--kp-text-secondary);
      }
    }
  }
</style>
