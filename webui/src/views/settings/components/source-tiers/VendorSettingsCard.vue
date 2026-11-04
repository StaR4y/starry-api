<script setup lang="ts">
  /**
   * 厂商的其余设置（主开关「启用分级」在概览里）：全端点统一（只有 Anthropic）、公开号池名称、会话保持、
   * 跨级保留槽、每级拒绝上限。含义写在文档的「厂商设置」里，这里只有名称、控件和随状态变化的提示。
   */
  import { t } from '@/i18n';
  import TierSectionHead from './TierSectionHead.vue';
  import TierSettingRow from './TierSettingRow.vue';
  import {
    DEFAULT_REFUSAL_CAP,
    MAX_REFUSAL_CAP,
    MIN_REFUSAL_CAP,
    type VendorDraft,
  } from './sourceTiersMeta';

  defineProps<{
    vendor: string;
    draft: VendorDraft;
    /** 当前版本能否运行全端点统一 */
    unifySupported: boolean;
    unifyNote?: string;
    disabled?: boolean;
  }>();
  /** 开关类的设置 */
  export type VendorSwitch =
    | 'unifyEndpoints'
    | 'publicListing'
    | 'stickySessions'
    | 'crossTierReservedSlot';

  const emit = defineEmits<{
    set: [key: VendorSwitch, value: boolean];
    'refusal-cap': [value: number];
  }>();

  function setRefusalCap(value: number | undefined | null) {
    emit('refusal-cap', typeof value === 'number' ? value : DEFAULT_REFUSAL_CAP);
  }
</script>

<template>
  <section class="vendor-settings">
    <TierSectionHead :title="t('厂商设置')" doc="settings" />
    <div class="vendor-settings__card surface-card">
      <TierSettingRow v-if="vendor === 'anthropic'" :title="t('全端点统一')" :note="unifyNote">
        <el-switch
          :model-value="draft.unifyEndpoints"
          :disabled="disabled || (!unifySupported && !draft.unifyEndpoints)"
          :aria-label="t('全端点统一')"
          @update:model-value="emit('set', 'unifyEndpoints', Boolean($event))"
        />
      </TierSettingRow>

      <TierSettingRow :title="t('公开号池名称')">
        <el-switch
          :model-value="draft.publicListing"
          :disabled="disabled"
          :aria-label="t('公开号池名称')"
          @update:model-value="emit('set', 'publicListing', Boolean($event))"
        />
      </TierSettingRow>

      <TierSettingRow :title="t('会话保持在降级号池')">
        <el-switch
          :model-value="draft.stickySessions"
          :disabled="disabled"
          :aria-label="t('会话保持在降级号池')"
          @update:model-value="emit('set', 'stickySessions', Boolean($event))"
        />
      </TierSettingRow>

      <TierSettingRow :title="t('跨级保留槽')">
        <el-switch
          :model-value="draft.crossTierReservedSlot"
          :disabled="disabled"
          :aria-label="t('跨级保留槽')"
          @update:model-value="emit('set', 'crossTierReservedSlot', Boolean($event))"
        />
      </TierSettingRow>

      <TierSettingRow :title="t('每级拒绝上限')">
        <el-input-number
          class="vendor-settings__number"
          size="small"
          :model-value="draft.refusalCap"
          :min="MIN_REFUSAL_CAP"
          :max="MAX_REFUSAL_CAP"
          :step="1"
          step-strictly
          :value-on-clear="DEFAULT_REFUSAL_CAP"
          :disabled="disabled"
          :aria-label="t('每级拒绝上限')"
          controls-position="right"
          @update:model-value="setRefusalCap"
        />
      </TierSettingRow>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .vendor-settings {
    container: vendor-settings / inline-size;
    min-width: 0;

    &__card {
      display: grid;
      grid-template-columns: minmax(0, 1fr);
      padding: 4px 16px;

      > :deep(.setting-row + .setting-row) {
        border-top: 1px solid var(--kp-divider);
      }
    }

    /* 放在阶梯下方、整行宽时排成两列，不再画分隔线 */
    @container vendor-settings (min-width: 560px) {
      &__card {
        grid-template-columns: repeat(2, minmax(0, 1fr));
        column-gap: 48px;
        padding: 6px 20px;

        > :deep(.setting-row + .setting-row) {
          border-top: 0;
        }
      }
    }

    &__number {
      width: 96px;
    }
  }
</style>
