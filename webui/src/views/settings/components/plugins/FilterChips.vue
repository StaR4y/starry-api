<script setup lang="ts">
  /** 一排互斥的筛选标签。再点一次选中的那个就取消，回到第一个（全部） */
  export interface ChipOption {
    value: string;
    label: string;
    /** 标签前的圆点颜色，没有就不画 */
    tone?: string;
  }

  const props = defineProps<{ modelValue: string; options: ChipOption[]; label: string }>();
  const emit = defineEmits<{ 'update:modelValue': [value: string] }>();

  function pick(value: string) {
    emit('update:modelValue', value === props.modelValue ? (props.options[0]?.value ?? '') : value);
  }
</script>

<template>
  <div class="chips" role="group" :aria-label="label">
    <button
      v-for="option in options"
      :key="option.value"
      type="button"
      class="chip"
      :class="[option.tone ? `tone-${option.tone}` : '', { 'is-selected': option.value === modelValue }]"
      :aria-pressed="option.value === modelValue"
      @click="pick(option.value)"
    >
      <i v-if="option.tone" />{{ option.label }}
    </button>
  </div>
</template>

<style scoped lang="scss">
  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }

  .chip {
    --chip-dot: var(--kp-text-muted);

    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 28px;
    padding: 0 12px;
    border: 1px solid var(--el-border-color);
    border-radius: 999px;
    font: inherit;
    font-size: 12.5px;
    color: var(--kp-text-secondary);
    background: var(--kp-surface);
    cursor: pointer;
    transition:
      color 0.16s ease,
      border-color 0.16s ease,
      background-color 0.16s ease;

    i {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: var(--chip-dot);
    }

    &:hover {
      color: var(--kp-text);
      border-color: color-mix(in srgb, var(--kp-primary) 45%, var(--el-border-color));
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 2px;
    }

    &.is-selected {
      font-weight: 600;
      color: var(--kp-primary);
      border-color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &.tone-success {
      --chip-dot: var(--kp-success);
    }

    &.tone-warning {
      --chip-dot: var(--kp-warning);
    }

    &.tone-danger {
      --chip-dot: var(--kp-danger);
    }

    &.tone-info {
      --chip-dot: var(--kp-primary);
    }
  }
</style>
