<script setup lang="ts">
  /**
   * 一张示意图：一个请求由 system、各轮消息组成，注入的文本落在哪里。选位置时看它，比读文字快。
   * 只是示意，不反映真实内容；「替换」时客户端自己的 system 被划掉。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { InjectionMode, InjectionPlace } from '@/api/promptInjection';

  const props = defineProps<{ place: InjectionPlace; mode: InjectionMode }>();

  type Box = 'system' | 'first' | 'middle' | 'last';
  const hit = computed<Box>(() => {
    if (props.place === 'first-user') return 'first';
    if (props.place === 'last-user') return 'last';
    return 'system';
  });
  const replaced = computed(() => props.place === 'system' && props.mode === 'replace');
  const before = computed(() => props.mode === 'before');
  const after = computed(() => props.mode === 'after');

  const boxes = computed(() => [
    { key: 'system' as Box, label: 'system' },
    { key: 'first' as Box, label: 'user' },
    { key: 'middle' as Box, label: '…' },
    { key: 'last' as Box, label: 'user' },
  ]);
</script>

<template>
  <div class="diagram" role="img" :aria-label="t('注入位置示意图')">
    <div
      v-for="box in boxes"
      :key="box.key"
      class="diagram__box"
      :class="{ 'is-dim': box.key === 'middle' }"
    >
      <span class="diagram__role">{{ box.label }}</span>
      <div class="diagram__body">
        <span v-if="hit === box.key && (before || replaced)" class="diagram__inject">
          {{ t('注入') }}
        </span>
        <template v-if="box.key !== 'middle'">
          <i class="diagram__bar" :class="{ 'is-struck': hit === box.key && replaced }" />
          <i class="diagram__bar is-short" :class="{ 'is-struck': hit === box.key && replaced }" />
        </template>
        <template v-else>
          <i class="diagram__bar is-short" />
        </template>
        <span v-if="hit === box.key && after" class="diagram__inject">{{ t('注入') }}</span>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
  .diagram {
    display: flex;
    flex-direction: column;
    gap: 6px;

    &__box {
      display: grid;
      grid-template-columns: 44px minmax(0, 1fr);
      align-items: stretch;
      gap: 8px;

      &.is-dim {
        opacity: 0.5;
      }
    }

    &__role {
      padding-top: 6px;
      font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
      font-size: 11.5px;
      color: var(--kp-text-muted);
      text-align: right;
    }

    &__body {
      display: flex;
      flex-direction: column;
      gap: 4px;
      padding: 6px 8px;
      border: 1px solid var(--el-border-color);
      border-radius: 6px;
      background: var(--kp-surface);
    }

    &__bar {
      display: block;
      width: 100%;
      height: 5px;
      border-radius: 3px;
      background: color-mix(in srgb, var(--kp-text-muted) 28%, transparent);

      &.is-short {
        width: 62%;
      }

      &.is-struck {
        background: color-mix(in srgb, var(--kp-danger) 38%, transparent);
        opacity: 0.7;
      }
    }

    &__inject {
      display: block;
      padding: 2px 8px;
      border: 1px dashed var(--kp-primary);
      border-radius: 4px;
      font-size: 11.5px;
      font-weight: 600;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }
  }
</style>
