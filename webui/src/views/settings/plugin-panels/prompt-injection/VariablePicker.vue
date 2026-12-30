<script setup lang="ts">
  /** 一排可点的变量芯片，点一下把 {{名字}} 交给上层插进文本里；悬停看含义 */
  import { t } from '@/i18n';
  import type { InjectionVariable } from '@/api/promptInjection';

  defineProps<{ variables: InjectionVariable[] }>();
  const emit = defineEmits<{ insert: [name: string] }>();

  function token(name: string) {
    return `{{${name}}}`;
  }
</script>

<template>
  <div v-if="variables.length" class="variables">
    <span class="variables__label">{{ t('插入变量') }}</span>
    <button
      v-for="variable in variables"
      :key="variable.name"
      type="button"
      class="variable"
      :title="variable.description"
      :aria-label="t('插入变量 {p0}', { p0: variable.name })"
      @click="emit('insert', variable.name)"
    >
      {{ token(variable.name) }}
    </button>
  </div>
</template>

<style scoped lang="scss">
  .variables {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;

    &__label {
      margin-right: 4px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }
  }

  .variable {
    padding: 2px 8px;
    border: 1px solid var(--el-border-color);
    border-radius: 6px;
    font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
    font-size: 12px;
    line-height: 18px;
    color: var(--kp-text-secondary);
    background: transparent;
    cursor: pointer;

    &:hover {
      border-color: var(--kp-primary);
      color: var(--kp-primary);
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 1px;
    }
  }
</style>
