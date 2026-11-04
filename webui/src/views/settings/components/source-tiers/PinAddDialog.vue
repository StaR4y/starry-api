<script setup lang="ts">
  /**
   * 把账号固定到一个号池（指定账号）。只列出这个厂商里还没有成员行的账号：固定过的、登记为中转的，
   * 以及在别的厂商登记为专用中转的都不能再选（一个账号在一个厂商里只能有一行，后者固定了也不会生效）。
   * 结果交回整个固定列表，仍是草稿。
   */
  import { computed, ref, watch } from 'vue';
  import { t } from '@/i18n';
  import type { Account } from '@/types/api';
  import { shorten } from '@/utils/format';
  import { pinChoices, type PinDraft, type TierDraft } from './sourceTiersMeta';

  const props = defineProps<{
    visible: boolean;
    pins: PinDraft[];
    tiers: TierDraft[];
    accounts: Account[];
    relayAccountIds: string[];
    /** 打开时预选的号池（行 key） */
    tierKey: string;
  }>();
  const emit = defineEmits<{
    'update:visible': [visible: boolean];
    'update:pins': [pins: PinDraft[]];
  }>();

  const picked = ref<string[]>([]);
  const target = ref('');
  const query = ref('');

  watch(
    () => props.visible,
    (visible) => {
      if (!visible) return;
      picked.value = [];
      query.value = '';
      target.value = props.tierKey || props.tiers[0]?.key || '';
    },
    { immediate: true },
  );

  const choices = computed(() =>
    pinChoices(props.accounts, props.pins, props.relayAccountIds, query.value),
  );

  function setQuery(value: string) {
    query.value = value;
  }

  function tierLabel(tier: TierDraft, index: number) {
    return `L${index + 1} · ${tier.name.trim() || tier.tierId}`;
  }

  function confirm() {
    if (!picked.value.length || !target.value) return;
    emit('update:pins', [
      ...props.pins,
      ...picked.value.map((accountId) => ({ accountId, tierKey: target.value })),
    ]);
    emit('update:visible', false);
  }
</script>

<template>
  <el-dialog
    :model-value="visible"
    append-to-body
    destroy-on-close
    width="min(520px, 94vw)"
    :title="t('指定账号')"
    @update:model-value="emit('update:visible', $event)"
  >
    <el-form label-position="top" @submit.prevent="confirm">
      <el-form-item :label="t('账号')">
        <el-select
          v-model="picked"
          multiple
          filterable
          collapse-tags
          collapse-tags-tooltip
          class="pin-add__picker"
          :filter-method="setQuery"
          :placeholder="t('选择账号')"
          :no-data-text="t('没有可添加的账号')"
        >
          <el-option
            v-for="account in choices"
            :key="account.accountId"
            :value="account.accountId"
            :label="account.email || account.accountId"
          >
            <span class="pin-add__option">
              <span>{{ account.email || account.accountId }}</span>
              <small>{{ shorten(account.accountId, 12, 6) }}</small>
            </span>
          </el-option>
        </el-select>
      </el-form-item>
      <el-form-item :label="t('固定到')">
        <el-select v-model="target" class="pin-add__picker">
          <el-option
            v-for="(tier, index) in tiers"
            :key="tier.key"
            :value="tier.key"
            :label="tierLabel(tier, index)"
          />
        </el-select>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="emit('update:visible', false)">{{ t('取消') }}</el-button>
      <el-button type="primary" :disabled="!picked.length || !target" @click="confirm">
        {{ t('添加') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .pin-add {
    &__picker {
      width: 100%;
    }

    &__option {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 12px;

      small {
        color: var(--kp-text-muted);
      }
    }
  }
</style>
