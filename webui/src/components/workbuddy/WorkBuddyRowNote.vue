<script setup lang="ts">
  /**
   * 账号管理里 WorkBuddy 账号那一行的补充说明：令牌快到期、需要重新登录、刷新令牌被上游拒绝但访问令牌还在用……
   * 这些提醒直接写在行里，不只藏在状态标签的悬停提示里（账号还能用的时候没有标签，说明就是唯一的提醒）。
   */
  import type { AccountRowView } from './workbuddyMeta';

  defineProps<{ row: AccountRowView }>();
</script>

<template>
  <p v-if="row.note" class="wb-note" :class="{ 'is-attention': row.attention }">{{ row.note }}</p>
</template>

<style scoped lang="scss">
  .wb-note {
    margin: 3px 0 0;
    color: var(--kp-text-muted);
    font-size: 12px;
    line-height: 1.5;

    &.is-attention {
      color: var(--kp-warning);
    }
  }
</style>
