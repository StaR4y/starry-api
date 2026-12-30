<script setup lang="ts">
  /**
   * 模板库：可以被规则引用的文本。内置的随插件发布，可以改（改了是覆盖版本，能还原）；你自己建的可以删。
   * 「用作规则」直接带着这个模板打开规则编辑器。
   */
  import { computed, ref } from 'vue';
  import { ElMessage } from 'element-plus';
  import { Plus } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import {
    isFailure,
    type InjectionTemplate,
    type InjectionTemplateSummary,
  } from '@/api/promptInjection';
  import SectionHead from './SectionHead.vue';
  import TemplateDialog from './TemplateDialog.vue';
  import { formatBytes, formatTokens, ruleFromTemplate } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const panel = useInjectionPanel();
  const templates = computed(() => panel.templates.value);

  const dialog = ref<{ open: boolean; template: InjectionTemplate | null }>({
    open: false,
    template: null,
  });

  function create() {
    dialog.value = { open: true, template: null };
  }

  async function open(summary: InjectionTemplateSummary) {
    try {
      const result = await panel.client.getTemplate(summary.id);
      if (isFailure(result)) {
        ElMessage.error(result.message);
        return;
      }
      dialog.value = { open: true, template: result.template };
    } catch {
      /* 请求失败时全局拦截器已经提示 */
    }
  }

  function useAsRule(summary: InjectionTemplateSummary) {
    if (panel.rules.value.length >= panel.limits.value.maxRules) {
      ElMessage.warning(t('规则最多 {p0} 条', { p0: panel.limits.value.maxRules }));
      return;
    }
    panel.openNew(ruleFromTemplate(summary));
  }

  function badge(summary: InjectionTemplateSummary): string {
    if (summary.locked) return t('内置 · 只读');
    if (summary.overridden) return t('内置 · 已修改');
    return summary.builtin ? t('内置') : t('自建');
  }
</script>

<template>
  <section class="templates" :aria-label="t('模板库')">
    <SectionHead :title="t('模板库')" :count="templates.length">
      <el-button type="primary" :icon="Plus" @click="create">{{ t('新建模板') }}</el-button>
    </SectionHead>

    <div v-if="templates.length" class="templates__grid">
      <article
        v-for="template in templates"
        :key="template.id"
        class="template surface-card"
        :aria-busy="panel.isBusy(`template:${template.id}`) ? 'true' : undefined"
      >
        <header class="template__head">
          <strong class="template__name" :title="template.name">{{ template.name }}</strong>
          <span class="template__badge" :class="{ 'is-custom': !template.builtin }">{{
            badge(template)
          }}</span>
        </header>
        <p class="template__desc">{{ template.description || t('没有描述') }}</p>
        <div v-if="template.tags.length" class="template__tags">
          <span v-for="tag in template.tags" :key="tag" class="template__tag">{{ tag }}</span>
        </div>
        <p class="template__meta">
          {{ formatBytes(template.bytes) }} · {{ formatTokens(template.tokens) }}
          <template v-if="template.usedBy > 0">
            · {{ t('被 {p0} 条规则使用', { p0: template.usedBy }) }}
          </template>
        </p>
        <footer class="template__actions">
          <el-button size="small" type="primary" plain @click="useAsRule(template)">
            {{ t('用作规则') }}
          </el-button>
          <el-button size="small" @click="open(template)">
            {{ template.locked ? t('查看') : t('查看 / 编辑') }}
          </el-button>
          <el-button
            v-if="template.overridden"
            size="small"
            text
            :disabled="panel.isBusy(`template:${template.id}`)"
            @click="panel.restoreTemplate(template)"
          >
            {{ t('还原') }}
          </el-button>
          <el-button
            v-if="!template.builtin"
            size="small"
            text
            class="template__danger"
            :disabled="panel.isBusy(`template:${template.id}`)"
            @click="panel.removeTemplate(template)"
          >
            {{ t('删除') }}
          </el-button>
        </footer>
      </article>
    </div>

    <div v-else class="templates__empty surface-card">
      <strong>{{ t('还没有模板') }}</strong>
      <p>{{ t('模板是可以被多条规则引用的文本，改一处，引用它的规则一起变。') }}</p>
      <el-button type="primary" :icon="Plus" @click="create">{{ t('新建模板') }}</el-button>
    </div>

    <TemplateDialog v-model="dialog.open" :template="dialog.template" />
  </section>
</template>

<style scoped lang="scss">
  .templates {
    min-width: 0;

    &__grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
      gap: 12px;
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 8px;
      padding: 40px 20px;
      text-align: center;

      strong {
        font-size: 15px;
        color: var(--kp-text);
      }

      p {
        max-width: 420px;
        margin: 0;
        font-size: 13px;
        line-height: 1.6;
        color: var(--kp-text-muted);
      }
    }
  }

  .template {
    display: flex;
    flex-direction: column;
    gap: 8px;
    min-width: 0;
    padding: 14px 16px 12px;

    &__head {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 10px;
    }

    &__name {
      overflow: hidden;
      font-size: 14.5px;
      font-weight: 600;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__badge {
      flex: 0 0 auto;
      padding: 1px 8px;
      border-radius: 999px;
      font-size: 11.5px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);

      &.is-custom {
        color: var(--kp-primary);
        background: var(--kp-primary-soft);
      }
    }

    &__desc {
      display: -webkit-box;
      flex: 1 1 auto;
      margin: 0;
      overflow: hidden;
      font-size: 12.5px;
      line-height: 1.6;
      color: var(--kp-text-muted);
      -webkit-box-orient: vertical;
      -webkit-line-clamp: 3;
      line-clamp: 3;
    }

    &__tags {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    &__tag {
      padding: 0 7px;
      border: 1px solid var(--el-border-color);
      border-radius: 6px;
      font-size: 11.5px;
      line-height: 18px;
      color: var(--kp-text-secondary);
    }

    &__meta {
      margin: 0;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__actions {
      display: flex;
      flex-wrap: wrap;
      gap: 4px 8px;
      margin-top: 4px;
      padding-top: 10px;
      border-top: 1px dashed var(--kp-divider);

      .el-button {
        margin: 0;
      }
    }

    &__danger {
      color: var(--el-color-danger);
    }
  }
</style>
