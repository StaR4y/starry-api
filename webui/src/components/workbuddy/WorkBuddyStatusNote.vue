<script setup lang="ts">
  /**
   * 账号管理里 WorkBuddy 账号的状态行补充：宿主自己的「状态」只知道账号是否启用、有没有报错，
   * 令牌快到期、需要重新登录、没登记到宿主这些只有插件知道，在状态下面用一个小标签说一句，悬停看原因。
   * 正常的账号不显示（免得每一行都多一个「正常」）。
   */
  import { computed } from 'vue';
  import type { AccountRowView } from './workbuddyMeta';

  const props = defineProps<{ row: AccountRowView }>();

  const visible = computed(() => props.row.attention || props.row.status === 'expiring');
</script>

<template>
  <el-tooltip v-if="visible" :content="row.note || row.tag.label" placement="top">
    <el-tag class="wb-status" size="small" effect="light" :type="row.tag.type">
      {{ row.tag.label }}
    </el-tag>
  </el-tooltip>
</template>

<style scoped lang="scss">
  .wb-status {
    height: auto;
    max-width: 100%;
    margin-top: 4px;
    padding: 2px 6px;
    line-height: 1.4;
    white-space: normal;
    cursor: default;
  }
</style>
