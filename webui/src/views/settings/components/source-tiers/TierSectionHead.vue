<script setup lang="ts">
  /** 号源分级页各区块共用的标题行：标题、指向文档对应章节的「说明」，右侧放这个区块的操作按钮 */
  import { t } from '@/i18n';
  import { sourceTiersDocLink, type SourceTiersDocSection } from './sourceTiersMeta';

  defineProps<{ title: string; doc?: SourceTiersDocSection }>();
</script>

<template>
  <header class="section-head">
    <div class="section-head__title">
      <h3>{{ title }}</h3>
      <a
        v-if="doc"
        class="section-head__doc"
        :href="sourceTiersDocLink(doc)"
        target="_blank"
        rel="noopener noreferrer"
      >
        {{ t('说明') }}
      </a>
    </div>
    <div v-if="$slots.default" class="section-head__actions">
      <slot />
    </div>
  </header>
</template>

<style scoped lang="scss">
  .section-head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    min-height: 32px;
    margin-bottom: 10px;

    &__title {
      display: flex;
      align-items: baseline;
      gap: 10px;
      min-width: 0;
    }

    h3 {
      margin: 0;
      font-size: 15px;
      font-weight: 600;
      color: var(--kp-text);
    }

    &__doc {
      font-size: 12px;
      color: var(--kp-text-muted);
      text-decoration: none;

      &:hover,
      &:focus-visible {
        color: var(--kp-primary);
        text-decoration: underline;
      }
    }

    &__actions {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }
  }
</style>
