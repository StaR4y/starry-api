<script setup lang="ts">
  /**
   * 模型管理里 WorkBuddy 厂商的「同步与设置」抽屉：总览（插件状态、数量、「同步模型」）、模型（未定价、上游已下线）、
   * 设置（自动同步、刷新提前量、登录用的出口代理通道、隐私）和最近活动。账号的登录、导入、刷新令牌、删除都在账号管理里。
   * 数据与操作在 useWorkBuddy，由打开它的页面创建并 provide；抽屉每次打开都重新读一次插件的状态。
   */
  import { watch } from 'vue';
  import { t } from '@/i18n';
  import ActivitySection from './ActivitySection.vue';
  import ModelsSection from './ModelsSection.vue';
  import SettingsSection from './SettingsSection.vue';
  import WorkBuddyOverview from './WorkBuddyOverview.vue';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  const visible = defineModel<boolean>('visible', { required: true });
  const panel = useWorkBuddyPanel();

  watch(visible, (open) => {
    if (open) void panel.load();
  });
</script>

<template>
  <el-drawer
    v-model="visible"
    append-to-body
    destroy-on-close
    size="min(760px, 100vw)"
    :title="t('WorkBuddy 同步与设置')"
  >
    <el-alert
      v-if="panel.offline.value"
      class="wb-drawer__alert"
      type="warning"
      show-icon
      :closable="false"
      :title="t('暂时连不上 WorkBuddy 插件（可能正在重载）。页面上的内容都还在。')"
    >
      <el-button size="small" @click="panel.load()">{{ t('重试') }}</el-button>
    </el-alert>

    <el-result
      v-if="panel.phase.value === 'unavailable'"
      icon="info"
      :title="t('WorkBuddy 插件没有在运行')"
      :sub-title="t('到「系统设置 → 插件开发」启动插件后，再回到这里。')"
    />

    <div v-else-if="panel.state.value" class="wb-drawer">
      <WorkBuddyOverview />
      <ModelsSection />
      <SettingsSection />
      <ActivitySection />
    </div>
    <el-skeleton v-else :rows="8" animated />
  </el-drawer>
</template>

<style scoped lang="scss">
  .wb-drawer {
    container: wb-page / inline-size;
    display: flex;
    flex-direction: column;
    gap: 22px;
    min-width: 0;

    &__alert {
      margin-bottom: 12px;
    }
  }
</style>
