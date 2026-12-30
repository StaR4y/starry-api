<script setup lang="ts">
  /**
   * 规则编辑器（抽屉，窄屏占满）：名称、备注和开关在最上面，下面分「内容 · 位置 · 适用范围 · 生效条件 · 高级」五页，
   * 底部是随表单更新的一句话，说清这条规则会对什么请求做什么。改的是一份副本，点「保存」才交给插件；
   * 有改动时关闭会先确认。保存失败时，插件指出的字段会落到对应的表单项上，并跳到那一页。
   */
  import { computed, ref, watch } from 'vue';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import { t } from '@/i18n';
  import { isFailure, type InjectionRule, type InjectionTemplate } from '@/api/promptInjection';
  import RuleAdvancedTab from './RuleAdvancedTab.vue';
  import RuleContentTab from './RuleContentTab.vue';
  import RulePlaceTab from './RulePlaceTab.vue';
  import RuleScheduleTab from './RuleScheduleTab.vue';
  import RuleScopeTab from './RuleScopeTab.vue';
  import {
    MAX_NOTE_CHARS,
    cleanRule,
    defaultVariables,
    emptyRule,
    normalizeRule,
    problemCounts,
    ruleProblems,
    ruleSentence,
    ruleSignature,
    tabOfField,
    type EditorTab,
  } from './promptInjectionMeta';
  import { provideRuleEditor } from './ruleEditorContext';
  import { useInjectionPanel } from './usePromptInjection';

  const panel = useInjectionPanel();

  const form = ref<InjectionRule>(emptyRule());
  const errors = ref<Record<string, string>>({});
  const tab = ref<EditorTab>('content');
  const saving = ref(false);
  let baseline = '';

  const visible = computed({
    get: () => panel.editor.visible,
    set: (value: boolean) => {
      panel.editor.visible = value;
    },
  });

  watch(
    () => panel.editor.visible,
    (open) => {
      if (!open) return;
      form.value = normalizeRule(JSON.parse(JSON.stringify(panel.editor.rule ?? emptyRule())));
      errors.value = {};
      tab.value = 'content';
      baseline = ruleSignature(form.value);
    },
    { immediate: true },
  );

  const adding = computed(
    () => !form.value.id || !panel.rules.value.some((rule) => rule.id === form.value.id),
  );
  const dirty = computed(() => ruleSignature(form.value) !== baseline);

  /* ---------- 各页共用的上下文 ---------- */

  const templateCache = new Map<string, InjectionTemplate>();
  async function template(id: string): Promise<InjectionTemplate | null> {
    const cached = templateCache.get(id);
    if (cached) return cached;
    try {
      const result = await panel.client.getTemplate(id);
      if (isFailure(result)) return null;
      templateCache.set(id, result.template);
      return result.template;
    } catch {
      return null;
    }
  }

  provideRuleEditor({
    form,
    errors,
    limits: panel.limits,
    templates: panel.templates,
    variables: computed(() => {
      const variables = panel.state.value?.variables ?? [];
      return variables.length ? variables : defaultVariables();
    }),
    models: panel.models,
    keys: panel.keys,
    keyLabel: panel.keyLabel,
    timezone: computed(() => panel.state.value?.timezone ?? ''),
    template,
  });

  /* ---------- 页签与摘要 ---------- */

  const counts = computed(() => problemCounts(errors.value));
  const tabs = computed<Array<{ key: EditorTab; label: string }>>(() => [
    { key: 'content', label: t('内容') },
    { key: 'place', label: t('位置') },
    { key: 'scope', label: t('适用范围') },
    { key: 'schedule', label: t('生效条件') },
    { key: 'advanced', label: t('高级') },
  ]);
  const TAB_ORDER: EditorTab[] = ['content', 'place', 'scope', 'schedule', 'advanced'];

  const sentence = computed(() =>
    ruleSentence(form.value, {
      templates: panel.templates.value,
      keyName: panel.keyLabel,
    }),
  );

  function clearError(field: string) {
    delete errors.value[field];
  }

  /** 有问题的字段所在的、最靠前的一页 */
  function firstProblemTab(problems: Record<string, string>): EditorTab {
    const counted = problemCounts(problems);
    return TAB_ORDER.find((key) => counted[key] > 0) ?? 'content';
  }

  /* ---------- 保存与关闭 ---------- */

  async function save() {
    if (saving.value) return;
    const problems = ruleProblems(
      form.value,
      panel.limits.value,
      panel.templates.value.map((item) => item.id),
    );
    if (Object.keys(problems).length > 0) {
      errors.value = problems;
      tab.value = firstProblemTab(problems);
      return;
    }
    saving.value = true;
    try {
      const wasAdding = adding.value;
      const result = await panel.saveRule(
        cleanRule(form.value),
        panel.editor.insertAt,
        true,
        wasAdding ? undefined : panel.editor.revision,
      );
      if (!result) return;
      if (isFailure(result)) {
        if (result.field) {
          errors.value = { [result.field]: result.message };
          tab.value = tabOfField(result.field);
        } else {
          ElMessage.error(result.message);
        }
        return;
      }
      ElMessage.success(wasAdding ? t('已添加') : t('已保存'));
      baseline = ruleSignature(form.value);
      visible.value = false;
    } finally {
      saving.value = false;
    }
  }

  async function beforeClose(done: () => void) {
    if (saving.value) return;
    if (!dirty.value) {
      done();
      return;
    }
    const discard = await ElMessageBox.confirm(
      t('这条规则有没保存的修改，关闭后会丢失。'),
      t('放弃修改？'),
      {
        type: 'warning',
        confirmButtonText: t('放弃修改'),
        cancelButtonText: t('继续编辑'),
      },
    )
      .then(() => true)
      .catch(() => false);
    if (discard) done();
  }
</script>

<template>
  <el-drawer
    v-model="visible"
    append-to-body
    size="min(780px, 100vw)"
    destroy-on-close
    :before-close="beforeClose"
    class="rule-editor"
  >
    <template #header="{ titleId, titleClass }">
      <span :id="titleId" :class="titleClass" class="rule-editor__title">
        {{ adding ? t('添加规则') : t('编辑规则') }}
        <code v-if="!adding" class="rule-editor__id">{{ form.id }}</code>
      </span>
    </template>

    <el-form label-position="top" class="rule-editor__form" @submit.prevent="save">
      <div class="rule-editor__top">
        <el-form-item class="rule-editor__name" :label="t('名称')" :error="errors.name">
          <el-input
            v-model="form.name"
            :maxlength="panel.limits.value.maxNameChars"
            show-word-limit
            @input="clearError('name')"
          />
        </el-form-item>
        <label class="rule-editor__enable">
          <span>{{ t('启用') }}</span>
          <el-switch v-model="form.enabled" :aria-label="t('启用')" />
        </label>
      </div>
      <el-form-item :label="t('备注')" :error="errors.note">
        <el-input
          v-model="form.note"
          :maxlength="MAX_NOTE_CHARS"
          show-word-limit
          :placeholder="t('写给自己看，可以留空')"
          @input="clearError('note')"
        />
      </el-form-item>

      <el-tabs v-model="tab" class="rule-editor__tabs" lazy>
        <el-tab-pane v-for="item in tabs" :key="item.key" :name="item.key">
          <template #label>
            <span class="rule-editor__tab">
              {{ item.label }}
              <i
                v-if="counts[item.key] > 0"
                class="rule-editor__dot"
                :title="t('这一页有需要修改的地方')"
              />
            </span>
          </template>
          <RuleContentTab v-if="item.key === 'content'" />
          <RulePlaceTab v-else-if="item.key === 'place'" />
          <RuleScopeTab v-else-if="item.key === 'scope'" />
          <RuleScheduleTab v-else-if="item.key === 'schedule'" />
          <RuleAdvancedTab v-else />
        </el-tab-pane>
      </el-tabs>
    </el-form>

    <template #footer>
      <p class="rule-editor__sentence" aria-live="polite">{{ sentence }}</p>
      <div class="rule-editor__actions">
        <el-button :disabled="saving" @click="beforeClose(() => (visible = false))">
          {{ t('取消') }}
        </el-button>
        <el-button type="primary" :loading="saving" @click="save">
          {{ adding ? t('添加') : t('保存') }}
        </el-button>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped lang="scss">
  .rule-editor {
    /* 错误提示占位排在输入框下面，不盖住后面的内容 */
    &__form :deep(.el-form-item__error) {
      position: static;
      padding-top: 4px;
    }

    &__title {
      display: inline-flex;
      align-items: center;
      gap: 10px;
      font-size: 16px;
      font-weight: 600;
    }

    &__id {
      padding: 1px 7px;
      border-radius: 6px;
      font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
      font-size: 12px;
      font-weight: 400;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);
    }

    &__top {
      display: flex;
      align-items: flex-start;
      gap: 16px;
    }

    &__name {
      flex: 1 1 auto;
      min-width: 0;
    }

    &__enable {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      flex: 0 0 auto;
      height: 32px;
      margin-top: 30px;
      font-size: 13.5px;
      color: var(--kp-text);
      cursor: pointer;
    }

    &__tab {
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }

    &__dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--kp-danger);
    }

    &__sentence {
      margin: 0 0 12px;
      padding: 10px 12px;
      border-radius: 8px;
      font-size: 13px;
      line-height: 1.6;
      color: var(--kp-text-secondary);
      background: var(--kp-primary-soft);
      overflow-wrap: anywhere;
    }

    &__actions {
      display: flex;
      justify-content: flex-end;
      gap: 10px;

      .el-button {
        margin: 0;
      }
    }
  }
</style>
