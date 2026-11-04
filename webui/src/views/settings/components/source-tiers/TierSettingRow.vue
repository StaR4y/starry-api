<script setup lang="ts">
  /**
   * 厂商设置的一项：左边是名称，右边是控件（开关或数字框）。含义写在文档里，这里不写说明；
   * note 是随状态变化的提示（当前版本不支持、刚打开时提醒先升级所有节点），以警示色显示在名称下方。
   */
  defineProps<{ title: string; note?: string }>();
</script>

<template>
  <div class="setting-row">
    <div class="setting-row__text">
      <span class="setting-row__title">{{ title }}</span>
      <p v-if="note" class="setting-row__note">{{ note }}</p>
    </div>
    <div class="setting-row__control">
      <slot />
    </div>
  </div>
</template>

<style scoped lang="scss">
  .setting-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    min-width: 0;
    min-height: 44px;
    padding: 6px 0;

    &__text {
      min-width: 0;
    }

    &__title {
      font-size: 14px;
      color: var(--kp-text);
    }

    &__note {
      margin: 2px 0 0;
      font-size: 12px;
      line-height: 1.5;
      color: var(--el-color-warning);
      overflow-wrap: anywhere;
    }

    &__control {
      display: flex;
      flex: 0 0 auto;
      align-items: center;
    }
  }
</style>
