<script setup lang="ts">
  /**
   * 规则编辑器「位置」页：文本加到请求的哪里。系统提示词和用户消息两类，每个选项写清做什么和有什么副作用，
   * 右边的示意图随选择变化。用户消息不能「替换」，选项里本来就没有。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import PlacementDiagram from './PlacementDiagram.vue';
  import {
    PLACE_GROUPS,
    placeLabel,
    placementKey,
    placementsOf,
    type PlacementOption,
  } from './promptInjectionMeta';
  import { useRuleEditor } from './ruleEditorContext';

  const { form, errors } = useRuleEditor();

  const current = computed(() => placementKey(form.value.place, form.value.mode));

  const groups = computed(() =>
    PLACE_GROUPS.map((place) => ({
      place,
      title: placeLabel(place),
      hint:
        place === 'system'
          ? t('每轮请求都带，位置固定，前缀缓存不受影响。')
          : place === 'first-user'
            ? t('整段对话里最早的那条用户消息。')
            : t('最近一条用户提问；工具返回的结果不算。'),
      options: placementsOf(place),
    })),
  );

  function choose(option: PlacementOption) {
    form.value.place = option.place;
    form.value.mode = option.mode;
    delete errors.value.place;
    delete errors.value.mode;
  }
</script>

<template>
  <div class="place-tab">
    <div class="place-tab__layout">
      <div class="place-tab__groups" role="radiogroup" :aria-label="t('注入位置')">
        <section v-for="group in groups" :key="group.place" class="group">
          <header class="group__head">
            <strong>{{ group.title }}</strong>
            <small>{{ group.hint }}</small>
          </header>
          <div class="group__options">
            <button
              v-for="option in group.options"
              :key="option.key"
              type="button"
              role="radio"
              class="option"
              :class="{ 'is-selected': current === option.key }"
              :aria-checked="current === option.key"
              @click="choose(option)"
            >
              <strong>{{ option.title() }}</strong>
              <span>{{ option.hint() }}</span>
              <em v-if="option.caution">{{ option.caution() }}</em>
            </button>
          </div>
        </section>
        <p v-if="errors.mode || errors.place" class="place-tab__error" role="alert">
          {{ errors.mode || errors.place }}
        </p>
      </div>

      <aside class="place-tab__side surface-card" :aria-label="t('注入位置示意图')">
        <PlacementDiagram :place="form.place" :mode="form.mode" />
      </aside>
    </div>
  </div>
</template>

<style scoped lang="scss">
  .place-tab {
    container: place-tab / inline-size;

    &__layout {
      display: grid;
      grid-template-columns: minmax(0, 1fr);
      gap: 16px;
      align-items: start;
    }

    &__groups {
      display: flex;
      flex-direction: column;
      gap: 16px;
      min-width: 0;
    }

    &__side {
      padding: 12px 14px;
    }

    &__error {
      margin: 0;
      font-size: 12.5px;
      color: var(--el-color-danger);
    }
  }

  @container place-tab (min-width: 600px) {
    .place-tab__layout {
      grid-template-columns: minmax(0, 1fr) 190px;
    }

    .place-tab__side {
      position: sticky;
      top: 0;
    }
  }

  .group {
    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 2px 10px;
      margin-bottom: 8px;

      strong {
        font-size: 14px;
        color: var(--kp-text);
      }

      small {
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__options {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(190px, 1fr));
      gap: 8px;
    }
  }

  .option {
    display: flex;
    flex-direction: column;
    gap: 3px;
    padding: 10px 12px;
    border: 1px solid var(--el-border-color);
    border-radius: 8px;
    font: inherit;
    text-align: left;
    background: var(--kp-surface);
    cursor: pointer;
    transition:
      border-color 0.16s ease,
      background-color 0.16s ease,
      box-shadow 0.16s ease;

    strong {
      font-size: 13.5px;
      color: var(--kp-text);
    }

    span {
      font-size: 12px;
      line-height: 1.5;
      color: var(--kp-text-muted);
    }

    em {
      font-size: 12px;
      font-style: normal;
      line-height: 1.5;
      color: var(--el-color-warning);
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
</style>
