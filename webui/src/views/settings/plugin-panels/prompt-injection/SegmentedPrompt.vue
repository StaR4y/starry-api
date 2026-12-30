<script setup lang="ts">
  /**
   * 合并后的一段文本，按来源分块：客户端自己的是灰色，每条规则加进去的各用一种颜色并标出规则名。
   * 太长的块只显示开头，写明完整大小。颜色按规则在列表里的位置轮换，同一条规则在各处同色。
   */
  import { t } from '@/i18n';
  import type { SimulateSegment } from '@/api/promptInjection';
  import { formatBytes, ruleIdOfSource, segmentTone } from './promptInjectionMeta';

  defineProps<{
    title: string;
    segments: SimulateSegment[];
    /** 规则 id，按列表顺序；用来给规则分配颜色 */
    ruleIds: string[];
  }>();

  function toneClass(segment: SimulateSegment, ruleIds: string[]) {
    const id = segment.ruleId ?? (segment.source ? ruleIdOfSource(segment.source) : undefined);
    const tone = segmentTone(ruleIds, id);
    return tone < 0 ? 'is-client' : `tone-${tone}`;
  }
</script>

<template>
  <section class="prompt">
    <h4 class="prompt__title">{{ title }}</h4>
    <p v-if="!segments.length" class="prompt__empty">{{ t('（没有）') }}</p>
    <ol v-else class="prompt__blocks">
      <li
        v-for="(segment, index) in segments"
        :key="index"
        class="block"
        :class="toneClass(segment, ruleIds)"
      >
        <header class="block__head">
          <strong>{{ segment.label || (segment.source ? segment.source : t('客户端')) }}</strong>
          <small>{{ formatBytes(segment.bytes) }}</small>
        </header>
        <pre class="block__text">{{ segment.text }}</pre>
        <p v-if="segment.truncated" class="block__note">
          {{ t('共 {p0}，已折叠，只显示开头。', { p0: formatBytes(segment.bytes) }) }}
        </p>
      </li>
    </ol>
  </section>
</template>

<style scoped lang="scss">
  .prompt {
    min-width: 0;

    &__title {
      margin: 0 0 8px;
      font-size: 13px;
      font-weight: 600;
      color: var(--kp-text-secondary);
    }

    &__empty {
      margin: 0;
      font-size: 12.5px;
      color: var(--kp-text-muted);
    }

    &__blocks {
      display: flex;
      flex-direction: column;
      gap: 6px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
  }

  .block {
    --tone: var(--kp-text-muted);

    padding: 8px 12px 8px 14px;
    border: 1px solid color-mix(in srgb, var(--tone) 28%, var(--el-border-color));
    border-left: 3px solid var(--tone);
    border-radius: 6px;
    background: color-mix(in srgb, var(--tone) 7%, transparent);

    &.tone-0 {
      --tone: var(--kp-primary);
    }

    &.tone-1 {
      --tone: var(--kp-accent);
    }

    &.tone-2 {
      --tone: var(--kp-success);
    }

    &.tone-3 {
      --tone: var(--kp-warning);
    }

    &.tone-4 {
      --tone: var(--kp-danger);
    }

    &.tone-5 {
      --tone: var(--el-color-info);
    }

    &__head {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 12px;

      strong {
        overflow: hidden;
        font-size: 12.5px;
        color: color-mix(in srgb, var(--tone) 78%, var(--kp-text));
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      small {
        flex: 0 0 auto;
        font-size: 11.5px;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text-muted);
      }
    }

    &__text {
      margin: 4px 0 0;
      max-height: 220px;
      overflow: auto;
      font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
      font-size: 12px;
      line-height: 1.6;
      color: var(--kp-text-secondary);
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }

    &__note {
      margin: 6px 0 0;
      font-size: 11.5px;
      color: var(--kp-text-muted);
    }
  }
</style>
