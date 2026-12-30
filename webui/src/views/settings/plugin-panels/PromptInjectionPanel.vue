<script setup lang="ts">
  /**
   * 提示词注入（插件 prompt-inject）的控制台面板。取代通用的插件设置表单：总览（是否在注入、总开关、几个数字），
   * 下面分「规则 · 试一试 · 活动 · 模板库 · 设置」。规则从上到下就是应用顺序；开关、排序、保存、删除都立刻生效，
   * 没有草稿和保存条。数据与操作在 prompt-injection/usePromptInjection，每个页签是 prompt-injection/ 下的组件。
   * 全局 axios 拦截器已经为失败的请求弹出提示，这里不再重复提示。
   */
  import { computed, nextTick, onMounted, ref } from 'vue';
  import { EditPen, Refresh } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import { t } from '@/i18n';
  import type { PluginModuleSettings } from '@/api/plugins';
  import ActivityTab from './prompt-injection/ActivityTab.vue';
  import InjectionOverview from './prompt-injection/InjectionOverview.vue';
  import RuleEditor from './prompt-injection/RuleEditor.vue';
  import RulesTab from './prompt-injection/RulesTab.vue';
  import SettingsTab from './prompt-injection/SettingsTab.vue';
  import SimulatorTab from './prompt-injection/SimulatorTab.vue';
  import TemplatesTab from './prompt-injection/TemplatesTab.vue';
  import { enabledRuleCount } from './prompt-injection/promptInjectionMeta';
  import {
    createInjectionPanel,
    provideInjectionPanel,
  } from './prompt-injection/usePromptInjection';

  const props = defineProps<{ pluginId: string; page: PluginModuleSettings | null }>();

  const panel = createInjectionPanel(props.pluginId, props.page?.models ?? []);
  provideInjectionPanel(panel);
  onMounted(() => panel.start());

  type TabKey = 'rules' | 'simulate' | 'activity' | 'templates' | 'settings';
  const tab = ref<TabKey>('rules');
  const tabButtons = ref<HTMLButtonElement[]>([]);

  const tabs = computed<Array<{ key: TabKey; label: string; count?: number }>>(() => [
    { key: 'rules', label: t('规则'), count: panel.rules.value.length },
    { key: 'simulate', label: t('试一试') },
    { key: 'activity', label: t('活动') },
    { key: 'templates', label: t('模板库'), count: panel.templates.value.length },
    { key: 'settings', label: t('设置') },
  ]);

  const current = computed(() => {
    switch (tab.value) {
      case 'simulate':
        return SimulatorTab;
      case 'activity':
        return ActivityTab;
      case 'templates':
        return TemplatesTab;
      case 'settings':
        return SettingsTab;
      default:
        return RulesTab;
    }
  });

  function onTabKey(event: KeyboardEvent, index: number) {
    const last = tabs.value.length - 1;
    let next = index;
    if (event.key === 'ArrowRight') next = index === last ? 0 : index + 1;
    else if (event.key === 'ArrowLeft') next = index === 0 ? last : index - 1;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = last;
    else return;
    event.preventDefault();
    tab.value = tabs.value[next].key;
    void nextTick(() => tabButtons.value[next]?.focus());
  }

  const effective = computed(() => enabledRuleCount(panel.rules.value));
  const broken = computed(
    () => panel.rules.value.filter((rule) => rule.enabled && rule.problems.length > 0).length,
  );
</script>

<template>
  <PageSection :title="t('提示词注入')" :subtitle="t('内容与界面')" :icon="EditPen">
    <template #actions>
      <el-tooltip v-if="panel.phase.value === 'ready'" :content="t('刷新')">
        <el-button
          :icon="Refresh"
          :loading="panel.refreshing.value"
          :aria-label="t('刷新')"
          @click="panel.load()"
        />
      </el-tooltip>
    </template>

    <el-skeleton v-if="panel.phase.value === 'loading'" class="pi-state" :rows="8" animated />

    <el-result
      v-else-if="panel.phase.value === 'unavailable'"
      class="pi-state"
      icon="info"
      :title="t('提示词注入插件没有在运行')"
      :sub-title="t('到「系统设置 → 插件开发」启动插件后，再回到这里。')"
    >
      <template #extra>
        <el-button type="primary" @click="panel.load(true)">{{ t('重新加载') }}</el-button>
      </template>
    </el-result>

    <el-result
      v-else-if="panel.phase.value === 'error'"
      class="pi-state"
      icon="warning"
      :title="t('提示词注入加载失败')"
      :sub-title="panel.errorMessage.value"
    >
      <template #extra>
        <el-button type="primary" @click="panel.load(true)">{{ t('重新加载') }}</el-button>
      </template>
    </el-result>

    <div v-else-if="panel.state.value" class="pi-page">
      <el-alert
        v-if="panel.offline.value"
        type="warning"
        show-icon
        :closable="false"
        :title="t('暂时连不上提示词注入插件（可能正在重载）。页面上的内容和编辑中的修改都还在。')"
      >
        <el-button size="small" @click="panel.load()">{{ t('重试') }}</el-button>
      </el-alert>

      <InjectionOverview
        :state="panel.state.value"
        :effective="effective"
        :broken="broken"
        :switching="panel.isBusy('master')"
        @update:enabled="panel.setEnabled"
      />

      <div class="pi-nav" role="tablist" :aria-label="t('提示词注入')">
        <button
          v-for="(item, index) in tabs"
          :id="`pi-tab-${item.key}`"
          :key="item.key"
          :ref="
            (el) => {
              if (el) tabButtons[index] = el as HTMLButtonElement;
            }
          "
          type="button"
          role="tab"
          class="pi-nav__item"
          :class="{ 'is-active': tab === item.key }"
          :aria-selected="tab === item.key"
          :aria-controls="tab === item.key ? `pi-panel-${item.key}` : undefined"
          :tabindex="tab === item.key ? 0 : -1"
          @click="tab = item.key"
          @keydown="onTabKey($event, index)"
        >
          {{ item.label }}
          <span v-if="item.count !== undefined" class="pi-nav__count">{{ item.count }}</span>
        </button>
      </div>

      <div
        :id="`pi-panel-${tab}`"
        class="pi-body"
        role="tabpanel"
        :aria-labelledby="`pi-tab-${tab}`"
      >
        <KeepAlive include="SimulatorTab">
          <component :is="current" />
        </KeepAlive>
      </div>

      <RuleEditor />
    </div>
  </PageSection>
</template>

<style scoped lang="scss">
  .pi-state {
    min-height: 320px;
  }

  .pi-page {
    container: pi-page / inline-size;
    display: flex;
    flex-direction: column;
    gap: 18px;
    min-width: 0;
  }

  .pi-nav {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;

    &__item {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      height: 34px;
      padding: 0 14px;
      border: 1px solid var(--el-border-color);
      border-radius: 999px;
      font: inherit;
      font-size: 13.5px;
      color: var(--kp-text-secondary);
      background: var(--kp-surface);
      cursor: pointer;
      transition:
        color 0.16s ease,
        border-color 0.16s ease,
        background-color 0.16s ease,
        box-shadow 0.16s ease;

      &:hover {
        color: var(--kp-text);
        border-color: color-mix(in srgb, var(--kp-primary) 45%, var(--el-border-color));
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: 2px;
      }

      &.is-active {
        font-weight: 600;
        color: var(--kp-primary);
        border-color: var(--kp-primary);
        background: var(--kp-primary-soft);
        box-shadow: 0 4px 14px color-mix(in srgb, var(--kp-primary) 18%, transparent);
      }
    }

    &__count {
      font-size: 12px;
      font-weight: 500;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);

      .is-active & {
        color: inherit;
      }
    }
  }

  .pi-body {
    min-width: 0;
  }
</style>
