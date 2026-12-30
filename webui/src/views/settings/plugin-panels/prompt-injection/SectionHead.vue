<script setup lang="ts">
  /** 面板各区块共用的标题行：标题、数量，右侧放这个区块的操作按钮 */
  defineProps<{ title: string; count?: number }>();
</script>

<template>
  <header class="pi-head">
    <div class="pi-head__title">
      <h3>{{ title }}</h3>
      <span v-if="count !== undefined" class="pi-head__count">{{ count }}</span>
    </div>
    <div v-if="$slots.default" class="pi-head__actions">
      <slot />
    </div>
  </header>
</template>

<style scoped lang="scss">
  .pi-head {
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

    &__count {
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__actions {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;

      :deep(.el-button + .el-button),
      :deep(.el-dropdown + .el-button),
      :deep(.el-button + .el-dropdown) {
        margin-left: 0;
      }
    }
  }
</style>
