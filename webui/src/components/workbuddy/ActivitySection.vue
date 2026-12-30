<script setup lang="ts">
  /**
   * 最近活动：插件记下的最近事件（登录、刷新、同步、出错），新的在前。只有说明文字，没有令牌和提示词。
   * 太多时先显示最近几条，其余折起来。
   */
  import { computed, ref } from 'vue';
  import { t } from '@/i18n';
  import WbSectionHead from './WbSectionHead.vue';
  import { activityRows, visibleItems } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  const FOLDED = 8;

  const panel = useWorkBuddyPanel();
  const open = ref(false);
  const rows = computed(() => activityRows(panel.state.value?.activity ?? [], panel.now.value));
  const view = computed(() => visibleItems(rows.value, open.value, FOLDED));
</script>

<template>
  <section class="activity" :aria-label="t('最近活动')">
    <WbSectionHead :title="t('最近活动')" :count="rows.length" />

    <p v-if="!rows.length" class="activity__empty surface-card">{{ t('还没有活动记录') }}</p>

    <ol v-else class="activity__list surface-card">
      <li v-for="row in view.shown" :key="row.key" class="event" :class="`is-${row.level}`">
        <span class="event__dot" aria-hidden="true" />
        <span class="sr-only">{{ row.levelLabel }}</span>
        <p class="event__text">{{ row.text }}</p>
        <time class="event__time" :title="row.absolute || undefined">{{ row.time }}</time>
      </li>
    </ol>

    <button
      v-if="view.hidden > 0 || (open && rows.length > FOLDED)"
      type="button"
      class="activity__more"
      :aria-expanded="open"
      @click="open = !open"
    >
      {{ open ? t('收起') : t('展开全部（{p0}）', { p0: rows.length }) }}
    </button>
  </section>
</template>

<style scoped lang="scss">
  .activity {
    container: wb-activity / inline-size;
    min-width: 0;

    &__empty {
      margin: 0;
      padding: 22px 20px;
      font-size: 13px;
      text-align: center;
      color: var(--kp-text-muted);
    }

    &__list {
      margin: 0;
      padding: 4px 0;
      list-style: none;
    }

    &__more {
      margin-top: 8px;
      padding: 0;
      border: 0;
      font: inherit;
      font-size: 12.5px;
      color: var(--kp-primary);
      background: none;
      cursor: pointer;

      &:hover {
        text-decoration: underline;
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: 2px;
        border-radius: 4px;
      }
    }
  }

  .sr-only {
    position: absolute;
    width: 1px;
    height: 1px;
    margin: -1px;
    padding: 0;
    overflow: hidden;
    clip: rect(0, 0, 0, 0);
    white-space: nowrap;
    border: 0;
  }

  .event {
    position: relative;
    display: grid;
    grid-template-columns: 8px minmax(0, 1fr) auto;
    align-items: baseline;
    gap: 2px 12px;
    padding: 8px 18px;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: var(--kp-text-muted);
      transform: translateY(-1px);
    }

    &.is-warn &__dot {
      background: var(--kp-warning);
    }

    &.is-error &__dot {
      background: var(--kp-danger);
    }

    &__text {
      margin: 0;
      min-width: 0;
      font-size: 13px;
      line-height: 1.55;
      color: var(--kp-text);
      overflow-wrap: anywhere;
    }

    &.is-error &__text {
      color: var(--el-color-danger);
    }

    &__time {
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      white-space: nowrap;
      color: var(--kp-text-muted);
    }
  }

  @container wb-activity (max-width: 420px) {
    .event {
      grid-template-columns: 8px minmax(0, 1fr);

      &__time {
        grid-column: 2;
      }
    }
  }
</style>
