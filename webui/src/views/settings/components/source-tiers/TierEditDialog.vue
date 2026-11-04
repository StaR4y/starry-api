<script setup lang="ts">
  /**
   * 添加或编辑一个号池：名称、标识、价格系数、自动收下的类别、用户可选、启用。
   * 对话框改的是一份副本，「确定」时交回整个号池列表（仍是草稿，点页面的「保存」才写入）；
   * 校验和页面保存用同一套规则（tierProblems），有问题时不能确定。
   */
  import { computed, ref, watch } from 'vue';
  import { t } from '@/i18n';
  import { ALLOCATION_CATEGORIES, type AllocationCategory } from '@/api/allocationDefaults';
  import { categoryMeta } from '../allocation/allocationMeta';
  import { MAX_PRICE_FACTOR, MAX_TIER_NAME, tierProblems, type TierDraft } from './sourceTiersMeta';

  const props = defineProps<{
    visible: boolean;
    tiers: TierDraft[];
    /** 要编辑的号池；新建时是还不在列表里的那一行 */
    tier: TierDraft | null;
  }>();
  const emit = defineEmits<{
    'update:visible': [visible: boolean];
    confirm: [tiers: TierDraft[]];
  }>();

  const form = ref<TierDraft | null>(null);
  const adding = computed(
    () => !!props.tier && !props.tiers.some((tier) => tier.key === props.tier?.key),
  );

  watch(
    () => [props.visible, props.tier] as const,
    ([visible, tier]) => {
      if (visible && tier) form.value = { ...tier, memberCategories: [...tier.memberCategories] };
    },
    { immediate: true },
  );

  /** 确定后的列表：编辑是原位替换，新建追加到最后 */
  const nextTiers = computed(() => {
    const draft = form.value;
    if (!draft) return props.tiers;
    return adding.value
      ? [...props.tiers, draft]
      : props.tiers.map((tier) => (tier.key === draft.key ? draft : tier));
  });
  const problems = computed(() =>
    form.value ? (tierProblems(nextTiers.value)[form.value.key] ?? {}) : {},
  );
  const valid = computed(
    () => !problems.value.id && !problems.value.name && !problems.value.factor,
  );
  const level = computed(() => {
    const index = nextTiers.value.findIndex((tier) => tier.key === form.value?.key);
    return index >= 0 ? index + 1 : props.tiers.length + 1;
  });

  /** 类别只能属于本厂商的一个号池：已被别的号池占用的选项禁用并写明在哪 */
  const categoryOptions = computed(() =>
    ALLOCATION_CATEGORIES.map((category) => {
      const owner = props.tiers.find(
        (other) => other.key !== form.value?.key && other.memberCategories.includes(category),
      );
      const title = categoryMeta(category).title;
      return {
        value: category,
        label: owner ? t('{p0}（已在「{p1}」）', { p0: title, p1: owner.name.trim() }) : title,
        disabled: !!owner,
      };
    }),
  );

  function setTierId(value: string) {
    if (form.value) form.value.tierId = value.toLowerCase().replace(/\s+/g, '');
  }

  function setFactor(value: number | undefined | null) {
    if (form.value) form.value.priceFactor = typeof value === 'number' ? value : 1;
  }

  function setCategories(value: AllocationCategory[]) {
    if (form.value) form.value.memberCategories = value;
  }

  function close() {
    emit('update:visible', false);
  }

  function confirm() {
    if (!form.value || !valid.value) return;
    emit('confirm', nextTiers.value);
    close();
  }
</script>

<template>
  <el-dialog
    :model-value="visible"
    append-to-body
    width="min(520px, 94vw)"
    @update:model-value="emit('update:visible', $event)"
  >
    <template #header="{ titleId, titleClass }">
      <span :id="titleId" :class="titleClass" class="tier-form__title">
        {{ adding ? t('添加号池') : t('编辑号池') }}
        <span class="tier-form__badge">L{{ level }}</span>
      </span>
    </template>

    <el-form v-if="form" label-position="top" class="tier-form" @submit.prevent="confirm">
      <el-form-item :label="t('名称')" :error="problems.name">
        <el-input v-model="form.name" :maxlength="MAX_TIER_NAME" show-word-limit />
      </el-form-item>

      <el-form-item :label="t('标识')" :error="problems.id">
        <el-input :model-value="form.tierId" :maxlength="32" @update:model-value="setTierId">
          <template #prefix>@</template>
        </el-input>
      </el-form-item>

      <el-form-item :label="t('价格系数')" :error="problems.factor">
        <el-input-number
          class="tier-form__factor"
          controls-position="right"
          :model-value="form.priceFactor"
          :min="0.000001"
          :max="MAX_PRICE_FACTOR"
          :step="0.1"
          :value-on-clear="1"
          @update:model-value="setFactor"
        />
      </el-form-item>

      <el-form-item :label="t('自动收下的类别')">
        <el-select
          class="tier-form__categories"
          multiple
          :model-value="form.memberCategories"
          :placeholder="t('不按类别收账号')"
          @update:model-value="setCategories($event as AllocationCategory[])"
        >
          <el-option
            v-for="option in categoryOptions"
            :key="option.value"
            :value="option.value"
            :label="option.label"
            :disabled="option.disabled"
          />
        </el-select>
      </el-form-item>

      <div class="tier-form__switches">
        <label>
          <el-switch v-model="form.userSelectable" />
          <span>{{ t('用户可选') }}</span>
        </label>
        <label>
          <el-switch v-model="form.enabled" />
          <span>{{ t('启用') }}</span>
        </label>
      </div>
    </el-form>

    <template #footer>
      <el-button @click="close">{{ t('取消') }}</el-button>
      <el-button type="primary" :disabled="!valid" @click="confirm">
        {{ adding ? t('添加') : t('确定') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .tier-form {
    &__title {
      display: inline-flex;
      align-items: center;
      gap: 10px;
    }

    &__badge {
      display: inline-grid;
      place-items: center;
      min-width: 32px;
      height: 24px;
      padding: 0 8px;
      border-radius: 6px;
      font-size: 12px;
      font-weight: 700;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &__factor {
      width: 180px;
    }

    &__categories {
      width: 100%;
    }

    &__switches {
      display: flex;
      flex-wrap: wrap;
      gap: 10px 32px;

      label {
        display: inline-flex;
        align-items: center;
        gap: 8px;
        font-size: 14px;
        color: var(--kp-text);
        cursor: pointer;
      }
    }
  }
</style>
