<script setup lang="ts">
  /**
   * 规则编辑器「内容」页：注入什么。引用模板库里的一份（改模板会同步到所有引用它的规则），或者把文本直接写在规则里；
   * 文本里可以用 {{变量}}，请求来时展开，页面给出字节数、估算 token 和可点的变量。
   */
  import { computed, nextTick, ref, watch } from 'vue';
  import type { InputInstance } from 'element-plus';
  import { t } from '@/i18n';
  import type { InjectionContentKind, InjectionTemplate } from '@/api/promptInjection';
  import VariablePicker from './VariablePicker.vue';
  import { byteLength, estimateTokens, formatBytes, formatTokens } from './promptInjectionMeta';
  import { useRuleEditor } from './ruleEditorContext';

  const { form, errors, limits, templates, variables, template } = useRuleEditor();

  const kinds = computed(() => [
    {
      value: 'template' as InjectionContentKind,
      title: t('引用模板'),
      hint: t('从模板库里选一份。模板改了，所有引用它的规则一起变。'),
    },
    {
      value: 'text' as InjectionContentKind,
      title: t('自定义文本'),
      hint: t('文本直接写在这条规则里，可以用变量。'),
    },
  ]);

  function clear(field: string) {
    delete errors.value[field];
  }

  function setKind(kind: InjectionContentKind) {
    form.value.content.kind = kind;
    clear('content.text');
    clear('content.templateId');
  }

  const selected = computed(() =>
    templates.value.find((item) => item.id === form.value.content.templateId),
  );

  /* ---------- 模板预览 ---------- */

  const peek = ref<{ open: boolean; loading: boolean; template: InjectionTemplate | null }>({
    open: false,
    loading: false,
    template: null,
  });

  watch(
    () => form.value.content.templateId,
    () => {
      peek.value = { open: false, loading: false, template: null };
    },
  );

  async function togglePeek() {
    if (peek.value.open) {
      peek.value.open = false;
      return;
    }
    const id = form.value.content.templateId;
    if (!id) return;
    peek.value = { open: true, loading: true, template: null };
    const loaded = await template(id);
    if (form.value.content.templateId !== id) return;
    peek.value = { open: true, loading: false, template: loaded };
  }

  /* ---------- 文本 ---------- */

  const input = ref<InputInstance | null>(null);
  const bytes = computed(() => byteLength(form.value.content.text));
  const tokens = computed(() => estimateTokens(form.value.content.text));
  const ratio = computed(() => bytes.value / limits.value.maxRuleTextBytes);

  /** 在光标处插入变量；没有光标（还没点进文本框）就加在末尾 */
  function insert(name: string) {
    const text = form.value.content.text;
    const area = input.value?.textarea;
    const start = area?.selectionStart ?? text.length;
    const end = area?.selectionEnd ?? start;
    const token = `{{${name}}}`;
    form.value.content.text = `${text.slice(0, start)}${token}${text.slice(end)}`;
    clear('content.text');
    void nextTick(() => {
      area?.focus();
      area?.setSelectionRange(start + token.length, start + token.length);
    });
  }
</script>

<template>
  <div class="content-tab">
    <div class="kinds" role="radiogroup" :aria-label="t('内容来源')">
      <button
        v-for="kind in kinds"
        :key="kind.value"
        type="button"
        role="radio"
        class="kind"
        :class="{ 'is-selected': form.content.kind === kind.value }"
        :aria-checked="form.content.kind === kind.value"
        @click="setKind(kind.value)"
      >
        <strong>{{ kind.title }}</strong>
        <span>{{ kind.hint }}</span>
      </button>
    </div>

    <template v-if="form.content.kind === 'template'">
      <el-form-item :label="t('模板')" :error="errors['content.templateId']">
        <el-select
          v-model="form.content.templateId"
          filterable
          :placeholder="t('选择模板')"
          @change="clear('content.templateId')"
        >
          <el-option v-for="item in templates" :key="item.id" :value="item.id" :label="item.name">
            <span class="option">
              <strong>{{ item.name }}</strong>
              <small>{{ formatBytes(item.bytes) }} · {{ formatTokens(item.tokens) }}</small>
            </span>
          </el-option>
        </el-select>
      </el-form-item>

      <div v-if="selected" class="picked surface-card">
        <p v-if="selected.description" class="picked__desc">{{ selected.description }}</p>
        <p class="picked__meta">
          {{ formatBytes(selected.bytes) }} · {{ formatTokens(selected.tokens) }}
          <template v-if="selected.overridden"> · {{ t('已修改') }}</template>
          <template v-else-if="selected.builtin"> · {{ t('内置') }}</template>
          <template v-if="selected.usedBy > 1">
            · {{ t('被 {p0} 条规则引用', { p0: selected.usedBy }) }}
          </template>
        </p>
        <el-button text size="small" @click="togglePeek">
          {{ peek.open ? t('收起内容') : t('查看内容') }}
        </el-button>
        <div v-if="peek.open" class="picked__peek">
          <el-skeleton v-if="peek.loading" :rows="3" animated />
          <template v-else-if="peek.template">
            <pre>{{ peek.template.text }}</pre>
            <p v-if="peek.template.truncated" class="picked__note">
              {{ t('只显示开头一段，完整内容太大。') }}
            </p>
          </template>
          <p v-else class="picked__note">{{ t('读取模板失败') }}</p>
        </div>
      </div>
    </template>

    <template v-else>
      <el-form-item :label="t('注入的文本')" :error="errors['content.text']">
        <el-input
          ref="input"
          v-model="form.content.text"
          type="textarea"
          :autosize="{ minRows: 8, maxRows: 18 }"
          :placeholder="t('例如：回答时使用简体中文，先给结论再给步骤。')"
          @input="clear('content.text')"
        />
      </el-form-item>
      <div class="meter" :class="{ 'is-warning': ratio > 0.9 && ratio <= 1, 'is-over': ratio > 1 }">
        <span>{{ formatBytes(bytes) }} / {{ formatBytes(limits.maxRuleTextBytes) }}</span>
        <span>{{ formatTokens(tokens) }}</span>
        <span v-if="ratio > 1">{{ t('超出上限，保存不了') }}</span>
      </div>

      <VariablePicker :variables="variables" @insert="insert" />
      <p class="content-tab__hint">{{ t('请求来时展开变量，不认识的变量原样保留。') }}</p>
    </template>
  </div>
</template>

<style scoped lang="scss">
  .content-tab {
    container: content-tab / inline-size;
    display: flex;
    flex-direction: column;
    gap: 14px;

    &__hint {
      margin: 0;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    :deep(.el-form-item) {
      margin-bottom: 0;
    }

    :deep(.el-select) {
      width: 100%;
    }
  }

  .kinds {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }

  .kind {
    display: flex;
    flex-direction: column;
    gap: 4px;
    padding: 12px 14px;
    border: 1px solid var(--el-border-color);
    border-radius: 8px;
    font: inherit;
    text-align: left;
    color: var(--kp-text-secondary);
    background: var(--kp-surface);
    cursor: pointer;
    transition:
      border-color 0.16s ease,
      background-color 0.16s ease,
      box-shadow 0.16s ease;

    strong {
      font-size: 14px;
      color: var(--kp-text);
    }

    span {
      font-size: 12.5px;
      line-height: 1.5;
      color: var(--kp-text-muted);
    }

    &:hover {
      border-color: color-mix(in srgb, var(--kp-primary) 45%, var(--el-border-color));
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 2px;
    }

    &.is-selected {
      border-color: var(--kp-primary);
      background: var(--kp-primary-soft);
      box-shadow: 0 4px 14px color-mix(in srgb, var(--kp-primary) 14%, transparent);

      strong {
        color: var(--kp-primary);
      }
    }
  }

  .option {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 16px;

    small {
      color: var(--kp-text-muted);
      font-variant-numeric: tabular-nums;
    }
  }

  .picked {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 4px;
    padding: 12px 14px;

    &__desc {
      margin: 0;
      font-size: 13px;
      line-height: 1.6;
      color: var(--kp-text-secondary);
    }

    &__meta {
      margin: 0;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__peek {
      width: 100%;
      margin-top: 4px;

      pre {
        max-height: 260px;
        margin: 0;
        padding: 10px 12px;
        overflow: auto;
        border-radius: 6px;
        font-family: var(
          --el-font-family-monospace,
          ui-monospace,
          SFMono-Regular,
          Menlo,
          monospace
        );
        font-size: 12px;
        line-height: 1.6;
        color: var(--kp-text-secondary);
        white-space: pre-wrap;
        overflow-wrap: anywhere;
        background: color-mix(in srgb, var(--kp-text-muted) 9%, transparent);
      }
    }

    &__note {
      margin: 6px 0 0;
      font-size: 12px;
      color: var(--kp-text-muted);
    }
  }

  .meter {
    display: flex;
    flex-wrap: wrap;
    gap: 4px 16px;
    font-size: 12px;
    font-variant-numeric: tabular-nums;
    color: var(--kp-text-muted);

    &.is-warning {
      color: var(--kp-warning);
    }

    &.is-over {
      color: var(--el-color-danger);
    }
  }

  @container content-tab (max-width: 520px) {
    .kinds {
      grid-template-columns: minmax(0, 1fr);
    }
  }
</style>
