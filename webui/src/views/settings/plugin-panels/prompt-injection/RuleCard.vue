<script setup lang="ts">
  /**
   * 规则列表里的一张卡片：上面是规则本身（顺序、名称、此刻会不会生效、开关、编辑和更多操作），
   * 下面是它做什么（位置与内容）、对谁做（范围）、什么时候做（条件），最后一行是命中统计。
   * 卡片只交回事件；开关、排序和删除由列表交给面板，保存即生效，没有草稿。
   */
  import { computed } from 'vue';
  import {
    Bottom,
    CopyDocument,
    Delete,
    Download,
    Edit,
    MoreFilled,
    Rank,
    Top,
  } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { InjectionRuleSummary } from '@/api/promptInjection';
  import { ruleChips, ruleStatLines, type Chip, type LabelContext } from './promptInjectionMeta';

  const props = defineProps<{
    rule: InjectionRuleSummary;
    index: number;
    count: number;
    context: LabelContext;
    /** 正在读取、切换或保存这条规则 */
    busy?: boolean;
    /** 列表正在排序或有别的操作进行中 */
    disabled?: boolean;
    /** 规则数还没到上限，可以复制 */
    canCopy: boolean;
  }>();
  const emit = defineEmits<{
    edit: [];
    duplicate: [];
    remove: [];
    export: [];
    move: [to: number];
    toggle: [enabled: boolean];
    'drag-start': [event: DragEvent];
    'drag-end': [];
  }>();

  const chips = computed(() => ruleChips(props.rule, props.context));
  const stats = computed(() => ruleStatLines(props.rule.stats));
  const broken = computed(() => props.rule.problems.length > 0);

  /** 右上角的状态：停用、有问题不会生效、生效中 */
  const state = computed(() => {
    if (!props.rule.enabled) return { tone: 'off', label: t('已停用'), hint: '' };
    if (broken.value)
      return { tone: 'bad', label: t('不会生效'), hint: props.rule.problems.join('\n') };
    return { tone: 'on', label: t('生效中'), hint: '' };
  });

  function chipClass(chip: Chip) {
    return chip.tone ? `is-${chip.tone}` : '';
  }

  function onCommand(command: string) {
    if (command === 'up') emit('move', props.index - 1);
    else if (command === 'down') emit('move', props.index + 1);
    else if (command === 'duplicate') emit('duplicate');
    else if (command === 'export') emit('export');
    else if (command === 'remove') emit('remove');
  }
</script>

<template>
  <article
    class="rule-card surface-card"
    :class="{ 'is-off': !rule.enabled, 'is-invalid': broken }"
    :aria-busy="busy ? 'true' : undefined"
  >
    <header class="rule-card__head">
      <span
        class="rule-card__handle"
        draggable="true"
        :title="t('拖动调整顺序')"
        @dragstart="emit('drag-start', $event)"
        @dragend="emit('drag-end')"
      >
        <el-icon><Rank /></el-icon>
      </span>
      <span class="rule-card__index" :title="t('应用顺序')">{{ index + 1 }}</span>

      <div class="rule-card__identity">
        <strong class="rule-card__name" :title="rule.name">{{ rule.name }}</strong>
        <el-tooltip :disabled="!state.hint" :content="state.hint" placement="top">
          <span
            class="rule-card__state"
            :class="`is-${state.tone}`"
            :tabindex="state.hint ? 0 : -1"
          >
            <i />{{ state.label }}
          </span>
        </el-tooltip>
      </div>

      <div class="rule-card__controls">
        <label class="rule-card__switch">
          <span>{{ t('启用') }}</span>
          <el-switch
            size="small"
            :model-value="rule.enabled"
            :loading="busy"
            :disabled="disabled || busy"
            :aria-label="t('启用规则「{p0}」', { p0: rule.name })"
            @update:model-value="emit('toggle', Boolean($event))"
          />
        </label>
        <el-tooltip :content="t('编辑规则')" placement="top">
          <el-button
            text
            circle
            :icon="Edit"
            :disabled="disabled || busy"
            :aria-label="t('编辑规则「{p0}」', { p0: rule.name })"
            @click="emit('edit')"
          />
        </el-tooltip>
        <el-dropdown trigger="click" :disabled="disabled || busy" @command="onCommand">
          <el-button
            text
            circle
            :icon="MoreFilled"
            :disabled="disabled || busy"
            :aria-label="t('更多操作')"
          />
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="up" :icon="Top" :disabled="index === 0">
                {{ t('上移') }}
              </el-dropdown-item>
              <el-dropdown-item command="down" :icon="Bottom" :disabled="index === count - 1">
                {{ t('下移') }}
              </el-dropdown-item>
              <el-dropdown-item
                command="duplicate"
                :icon="CopyDocument"
                :disabled="!canCopy"
                divided
              >
                {{ t('复制规则') }}
              </el-dropdown-item>
              <el-dropdown-item command="export" :icon="Download">
                {{ t('导出这条规则') }}
              </el-dropdown-item>
              <el-dropdown-item command="remove" :icon="Delete" divided>
                <span class="rule-card__danger">{{ t('删除规则') }}</span>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </header>

    <p v-if="rule.note" class="rule-card__note">{{ rule.note }}</p>
    <p v-if="broken" class="rule-card__problem" role="alert">
      {{ t('不会生效：{p0}', { p0: rule.problems.join('；') }) }}
    </p>

    <dl class="rule-card__body">
      <div class="rule-card__row">
        <dt>{{ t('位置') }}</dt>
        <dd class="rule-card__chips">
          <span
            v-for="chip in chips.where"
            :key="chip.key"
            class="rule-chip"
            :class="chipClass(chip)"
            :title="chip.title"
          >
            {{ chip.text }}
          </span>
        </dd>
      </div>
      <div class="rule-card__row">
        <dt>{{ t('内容') }}</dt>
        <dd class="rule-card__chips">
          <span
            v-for="chip in chips.what"
            :key="chip.key"
            class="rule-chip"
            :class="chipClass(chip)"
            :title="chip.title"
          >
            {{ chip.text }}
          </span>
        </dd>
      </div>
      <div class="rule-card__row">
        <dt>{{ t('范围') }}</dt>
        <dd class="rule-card__chips">
          <span
            v-for="chip in chips.scope"
            :key="chip.key"
            class="rule-chip"
            :class="chipClass(chip)"
            :title="chip.title"
          >
            {{ chip.text }}
          </span>
        </dd>
      </div>
      <div v-if="chips.when.length" class="rule-card__row">
        <dt>{{ t('条件') }}</dt>
        <dd class="rule-card__chips">
          <span
            v-for="chip in chips.when"
            :key="chip.key"
            class="rule-chip"
            :class="chipClass(chip)"
            :title="chip.title"
          >
            {{ chip.text }}
          </span>
        </dd>
      </div>
    </dl>

    <footer class="rule-card__stats" :aria-label="t('命中统计')">
      <span
        v-for="line in stats"
        :key="line.key"
        class="rule-stat"
        :class="line.tone ? `is-${line.tone}` : ''"
        :title="line.title || undefined"
      >
        {{ line.label }} <strong>{{ line.value }}</strong>
      </span>
    </footer>
  </article>
</template>

<style scoped lang="scss">
  .rule-card {
    container: rule-card / inline-size;
    padding: 14px 18px 12px;
    transition:
      opacity 0.16s ease,
      box-shadow 0.16s ease,
      border-color 0.16s ease;

    &.is-off {
      opacity: 0.62;
    }

    &.is-invalid {
      border-color: var(--el-color-danger);
    }

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 12px;
      min-width: 0;
    }

    &__handle {
      display: inline-grid;
      place-items: center;
      width: 18px;
      height: 28px;
      margin-left: -6px;
      color: var(--kp-text-muted);
      cursor: grab;
      user-select: none;

      &:active {
        cursor: grabbing;
      }
    }

    &__index {
      display: inline-grid;
      place-items: center;
      min-width: 26px;
      height: 26px;
      padding: 0 7px;
      border-radius: 7px;
      font-size: 12.5px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &__identity {
      display: flex;
      flex: 1 1 240px;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 12px;
      min-width: 0;
    }

    &__name {
      overflow: hidden;
      max-width: 100%;
      font-size: 15px;
      font-weight: 600;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__state {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 2px 9px;
      border-radius: 999px;
      font-size: 12px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);

      i {
        width: 7px;
        height: 7px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.is-on {
        color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-success) 14%, transparent);

        i {
          background: var(--kp-success);
          box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 22%, transparent);
        }
      }

      &.is-bad {
        color: var(--el-color-danger);
        background: color-mix(in srgb, var(--kp-danger) 12%, transparent);

        i {
          background: var(--kp-danger);
        }
      }
    }

    &__controls {
      display: flex;
      align-items: center;
      gap: 4px 14px;
      margin-left: auto;

      .el-button {
        margin: 0;
      }
    }

    &__switch {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      white-space: nowrap;
      cursor: pointer;
    }

    &__note {
      margin: 8px 0 0;
      font-size: 12.5px;
      line-height: 1.55;
      color: var(--kp-text-muted);
      overflow-wrap: anywhere;
    }

    &__problem {
      margin: 8px 0 0;
      font-size: 12.5px;
      color: var(--el-color-danger);
      overflow-wrap: anywhere;
    }

    /* 标签列按最宽的标签定宽（中文很窄，英文「Placement」要宽些），各行的内容对齐 */
    &__body {
      display: grid;
      grid-template-columns: max-content minmax(0, 1fr);
      align-items: start;
      gap: 8px 12px;
      margin: 12px 0 0;
      padding-top: 12px;
      border-top: 1px solid var(--kp-divider);
    }

    &__row {
      display: contents;

      dt {
        padding-top: 3px;
        font-size: 12px;
        color: var(--kp-text-muted);
      }

      dd {
        margin: 0;
        min-width: 0;
      }
    }

    &__chips {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
    }

    &__stats {
      display: flex;
      flex-wrap: wrap;
      gap: 4px 18px;
      margin-top: 12px;
      padding-top: 10px;
      border-top: 1px dashed var(--kp-divider);
    }
  }

  .rule-chip {
    display: inline-flex;
    align-items: center;
    max-width: 100%;
    padding: 2px 8px;
    border: 1px solid var(--el-border-color);
    border-radius: 6px;
    overflow: hidden;
    font-size: 12px;
    line-height: 18px;
    color: var(--kp-text-secondary);
    text-overflow: ellipsis;
    white-space: nowrap;

    &.is-primary {
      border-color: color-mix(in srgb, var(--kp-primary) 38%, var(--el-border-color));
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &.is-warning {
      border-color: color-mix(in srgb, var(--el-color-warning) 55%, transparent);
      color: var(--el-color-warning);
    }

    &.is-danger {
      border-color: color-mix(in srgb, var(--el-color-danger) 55%, transparent);
      color: var(--el-color-danger);
    }

    &.is-muted {
      border-style: dashed;
      color: var(--kp-text-muted);
    }
  }

  .rule-stat {
    font-size: 12px;
    font-variant-numeric: tabular-nums;
    color: var(--kp-text-muted);

    strong {
      font-weight: 600;
      color: var(--kp-text-secondary);
    }

    &.is-warning {
      cursor: help;

      strong {
        color: var(--kp-warning);
      }
    }
  }

  /* 窄的时候：第一行是手柄、序号和右边的控件，名称与状态另起一行 */
  @container rule-card (max-width: 560px) {
    .rule-card__head {
      display: grid;
      grid-template-columns: auto auto minmax(0, 1fr) auto;
      align-items: center;
      gap: 8px 10px;
    }

    .rule-card__controls {
      grid-column: 4;
      grid-row: 1;
      margin-left: 0;
    }

    .rule-card__identity {
      grid-column: 1 / -1;
      grid-row: 2;
    }
  }
</style>

<!--
  下拉菜单渲染在 body 下面，带不上这个组件的 scoped 标记，所以这条规则不能写在上面的 scoped 样式里。
  「divided」的菜单项会把 class 落到分隔线上，所以用里面的 span 来认这一项。
-->
<style lang="scss">
  .el-dropdown-menu__item:has(> .rule-card__danger) {
    color: var(--el-color-danger);
  }
</style>
