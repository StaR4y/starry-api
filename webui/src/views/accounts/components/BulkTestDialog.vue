<script setup lang="ts">
  /**
   * 「一键测试」的确认对话框：选范围（全部 / 当前筛选 / 勾选的）、并发数，以及两个会动到账号状态的开关。
   *
   * 默认只读：已停用、挂起、额度用尽的账号跳过，也不改任何账号的状态。后台的「测试后更新账号状态」会让测试成功的
   * 账号重新启用（包括管理员手动停用的），所以一键测试全部账号时它默认关着，要用得自己勾上。
   */
  import { computed, ref, watch } from 'vue';
  import { t } from '@/i18n';
  import {
    BULK_TEST_DEFAULT_CONCURRENCY,
    BULK_TEST_MAX_CONCURRENCY,
    type BulkTestScope,
  } from '../bulkTest';
  import type { BulkTestRunOptions } from '../useBulkTest';

  const props = defineProps<{
    visible: boolean;
    /** 全部账号的个数 */
    allCount: number;
    /** 当前筛选出来的个数；没有筛选时是 null（不提供这个范围） */
    filteredCount: number | null;
    /** 表格里勾选的个数；没有勾选时是 0（不提供这个范围） */
    selectedCount: number;
  }>();

  const emit = defineEmits<{
    (e: 'update:visible', value: boolean): void;
    (e: 'start', scope: BulkTestScope, options: BulkTestRunOptions): void;
  }>();

  const visibleValue = computed({
    get: () => props.visible,
    set: (value: boolean) => emit('update:visible', value),
  });

  const scope = ref<BulkTestScope>('all');
  const concurrency = ref(BULK_TEST_DEFAULT_CONCURRENCY);
  const includeInactive = ref(false);
  const updateStatus = ref(false);

  // 每次打开都回到最稳妥的默认：测全部、只读
  watch(
    () => props.visible,
    (visible) => {
      if (!visible) return;
      scope.value = props.selectedCount > 0 ? 'selected' : 'all';
      concurrency.value = BULK_TEST_DEFAULT_CONCURRENCY;
      includeInactive.value = false;
      updateStatus.value = false;
    },
  );

  const count = computed(() =>
    scope.value === 'selected'
      ? props.selectedCount
      : scope.value === 'filtered'
        ? (props.filteredCount ?? 0)
        : props.allCount,
  );

  function start() {
    if (count.value === 0) return;
    emit('start', scope.value, {
      concurrency: concurrency.value,
      includeInactive: includeInactive.value,
      updateStatus: updateStatus.value,
    });
  }
</script>

<template>
  <el-dialog v-model="visibleValue" :title="t('一键测试账号')" width="min(520px, calc(100vw - 32px))">
    <p class="bulk-dialog__lead">
      {{ t('给每个账号发一条很短的测试请求，只消耗极少的额度。每个账号用它自己在「测试」里选的模型，没选过就用默认模型。') }}
    </p>

    <el-form label-position="top" @submit.prevent>
      <el-form-item :label="t('测试范围')">
        <el-radio-group v-model="scope" class="bulk-dialog__scope">
          <el-radio value="all">{{ t('全部账号（{p0}）', { p0: allCount }) }}</el-radio>
          <el-radio v-if="filteredCount !== null" value="filtered">
            {{ t('当前筛选结果（{p0}）', { p0: filteredCount }) }}
          </el-radio>
          <el-radio v-if="selectedCount > 0" value="selected">
            {{ t('表格里勾选的（{p0}）', { p0: selectedCount }) }}
          </el-radio>
        </el-radio-group>
      </el-form-item>

      <el-form-item :label="t('同时测试的账号数')">
        <el-input-number
          v-model="concurrency"
          :min="1"
          :max="BULK_TEST_MAX_CONCURRENCY"
          :step="1"
          step-strictly
        />
        <p class="bulk-dialog__hint bulk-dialog__hint--field">
          {{ t('账号多时可以调大，但太快可能触发上游限流；默认 {p0} 个。', { p0: BULK_TEST_DEFAULT_CONCURRENCY }) }}
        </p>
      </el-form-item>

      <div class="bulk-dialog__checks">
        <el-checkbox v-model="includeInactive">
          {{ t('也测试已停用、挂起、额度用尽的账号') }}
        </el-checkbox>
        <p class="bulk-dialog__hint">{{ t('默认跳过它们，结果里标为「跳过」。') }}</p>

        <el-checkbox v-model="updateStatus">{{ t('测试后更新账号状态') }}</el-checkbox>
        <p class="bulk-dialog__hint bulk-dialog__hint--warn">
          {{
            t('开启后：测试成功的账号会恢复可用（包括你手动停用的），失败的会按原因标记额度用尽或停用。不开启则只看结果，不改动账号状态。')
          }}
        </p>
      </div>
    </el-form>

    <template #footer>
      <el-button @click="visibleValue = false">{{ t('取消') }}</el-button>
      <el-button type="primary" :disabled="count === 0" @click="start">
        {{ t('开始测试（{p0} 个账号）', { p0: count }) }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .bulk-dialog {
    &__lead {
      margin: 0 0 16px;
      color: var(--kp-text-secondary);
      font-size: 13px;
      line-height: 1.6;
    }

    &__scope {
      display: flex;
      flex-direction: column;
      align-items: flex-start;
      gap: 6px;
    }

    &__checks {
      display: grid;
      gap: 2px;
    }

    &__hint {
      margin: 0 0 8px 24px;
      color: var(--kp-text-muted);
      font-size: 12px;
      line-height: 1.55;

      &--warn {
        color: var(--kp-warning);
      }

      /* 表单项里的说明：独占一行、不缩进 */
      &--field {
        flex: 1 0 100%;
        margin: 6px 0 0;
      }
    }
  }
</style>
