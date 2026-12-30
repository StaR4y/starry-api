<script setup lang="ts">
  /**
   * 新建或编辑模板。内置模板可以改，改了就是一份覆盖版本（模板库里可以还原）；只读的模板（太大或被锁定）
   * 只能看开头一段。保存的错误按插件指出的字段落到表单项上。
   */
  import { computed, nextTick, ref, watch } from 'vue';
  import type { InputInstance } from 'element-plus';
  import { ElMessage } from 'element-plus';
  import { t } from '@/i18n';
  import { isFailure, type InjectionTemplate } from '@/api/promptInjection';
  import VariablePicker from './VariablePicker.vue';
  import {
    MAX_DESCRIPTION_CHARS,
    MAX_TAGS,
    MAX_TAG_CHARS,
    byteLength,
    defaultVariables,
    estimateTokens,
    formatBytes,
    formatTokens,
    templateProblems,
  } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const props = defineProps<{
    modelValue: boolean;
    /** 要编辑的模板；null 表示新建 */
    template: InjectionTemplate | null;
  }>();
  const emit = defineEmits<{ 'update:modelValue': [visible: boolean] }>();

  const panel = useInjectionPanel();
  const form = ref({ name: '', description: '', tags: [] as string[], text: '' });
  const errors = ref<Record<string, string>>({});
  const saving = ref(false);
  const input = ref<InputInstance | null>(null);

  /** 只读：被锁定的内置模板，或正文太大只读到了开头 */
  const readonly = computed(
    () => !!props.template && (props.template.locked || props.template.truncated),
  );
  const editingBuiltin = computed(() => !!props.template?.builtin && !props.template.locked);
  const variables = computed(() => {
    const list = panel.state.value?.variables ?? [];
    return list.length ? list : defaultVariables();
  });

  watch(
    () => [props.modelValue, props.template] as const,
    ([open, template]) => {
      if (!open) return;
      errors.value = {};
      form.value = template
        ? {
            name: template.name,
            description: template.description,
            tags: [...template.tags],
            text: template.text,
          }
        : { name: '', description: '', tags: [], text: '' };
    },
    { immediate: true },
  );

  const bytes = computed(() => byteLength(form.value.text));
  const tokens = computed(() => estimateTokens(form.value.text));
  const limit = computed(() => panel.limits.value.maxRuleTextBytes);

  function clear(field: string) {
    delete errors.value[field];
  }

  function insert(name: string) {
    const area = input.value?.textarea;
    const text = form.value.text;
    const start = area?.selectionStart ?? text.length;
    const end = area?.selectionEnd ?? start;
    const token = `{{${name}}}`;
    form.value.text = `${text.slice(0, start)}${token}${text.slice(end)}`;
    clear('text');
    void nextTick(() => {
      area?.focus();
      area?.setSelectionRange(start + token.length, start + token.length);
    });
  }

  async function save() {
    if (saving.value || readonly.value) return;
    const draft = {
      id: props.template?.id,
      name: form.value.name.trim(),
      description: form.value.description.trim(),
      tags: form.value.tags.map((tag) => tag.trim()).filter(Boolean),
      text: form.value.text,
    };
    const problems = templateProblems(draft, panel.limits.value);
    if (Object.keys(problems).length) {
      errors.value = problems;
      return;
    }
    saving.value = true;
    try {
      const result = await panel.saveTemplate(draft);
      if (!result) return;
      if (isFailure(result)) {
        if (result.field) errors.value = { [result.field]: result.message };
        else ElMessage.error(result.message);
        return;
      }
      ElMessage.success(t('已保存'));
      emit('update:modelValue', false);
    } finally {
      saving.value = false;
    }
  }
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    append-to-body
    :title="template ? (readonly ? t('查看模板') : t('编辑模板')) : t('新建模板')"
    width="min(720px, 94vw)"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-form label-position="top" class="template-form" @submit.prevent="save">
      <el-alert
        v-if="template && template.locked"
        type="info"
        show-icon
        :closable="false"
        :title="t('这是随插件发布的原文，只读。要改就新建一个模板，或在规则里用自定义文本。')"
      />
      <el-alert
        v-else-if="template && template.truncated"
        type="info"
        show-icon
        :closable="false"
        :title="t('正文太大，这里只显示开头一段，不能编辑。')"
      />
      <el-alert
        v-else-if="editingBuiltin"
        type="info"
        show-icon
        :closable="false"
        :title="t('保存后会覆盖内置版本，随时可以在模板库里还原。')"
      />

      <el-form-item :label="t('名称')" :error="errors.name">
        <el-input
          v-model="form.name"
          :maxlength="panel.limits.value.maxNameChars"
          show-word-limit
          :disabled="readonly"
          @input="clear('name')"
        />
      </el-form-item>

      <el-form-item :label="t('描述')" :error="errors.description">
        <el-input
          v-model="form.description"
          :maxlength="MAX_DESCRIPTION_CHARS"
          show-word-limit
          :disabled="readonly"
          @input="clear('description')"
        />
      </el-form-item>

      <el-form-item :label="t('标签')" :error="errors.tags">
        <el-select
          v-model="form.tags"
          multiple
          filterable
          allow-create
          default-first-option
          :reserve-keyword="false"
          :disabled="readonly"
          :placeholder="
            t('最多 {p0} 个，每个不超过 {p1} 个字符', { p0: MAX_TAGS, p1: MAX_TAG_CHARS })
          "
          @change="clear('tags')"
        />
      </el-form-item>

      <el-form-item :label="t('正文')" :error="errors.text">
        <el-input
          ref="input"
          v-model="form.text"
          type="textarea"
          :autosize="{ minRows: 8, maxRows: 16 }"
          :readonly="readonly"
          @input="clear('text')"
        />
      </el-form-item>
      <div v-if="!readonly" class="template-form__meter" :class="{ 'is-over': bytes > limit }">
        <span>{{ formatBytes(bytes) }} / {{ formatBytes(limit) }}</span>
        <span>{{ formatTokens(tokens) }}</span>
      </div>
      <VariablePicker v-if="!readonly" :variables="variables" @insert="insert" />
    </el-form>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">
        {{ readonly ? t('关闭') : t('取消') }}
      </el-button>
      <el-button v-if="!readonly" type="primary" :loading="saving" @click="save">
        {{ t('保存') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .template-form {
    display: flex;
    flex-direction: column;
    gap: 14px;

    :deep(.el-form-item) {
      margin-bottom: 0;
    }

    :deep(.el-form-item__error) {
      position: static;
      padding-top: 4px;
    }

    :deep(.el-select) {
      width: 100%;
    }

    &__meter {
      display: flex;
      flex-wrap: wrap;
      gap: 4px 16px;
      margin-top: -8px;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);

      &.is-over {
        color: var(--el-color-danger);
      }
    }
  }
</style>
