<script setup lang="ts">
  /**
   * 操作审计的一行：一次接口调用，或合在一起的若干次相同的调用。
   * 收起时看得到什么时候、什么结果、谁调用了哪个接口、对象是什么、多快；点开是全部字段。
   */
  import { computed } from 'vue';
  import { ArrowRight } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { formatDateTime, formatNumber } from '@/utils/format';
  import {
    actionLabel,
    addressOf,
    answerCode,
    callerOf,
    clock,
    codeMeaning,
    detailHighlight,
    detailOf,
    formatDuration,
    objectOf,
    outcomeView,
    sourceOf,
    type AuditLine,
  } from './pluginMeta';

  const props = defineProps<{
    line: AuditLine;
    open: boolean;
    /** 已知的管理员 id → 用户名，给没有存名字的旧记录用 */
    names: ReadonlyMap<string, string>;
  }>();
  defineEmits<{ toggle: [] }>();

  const row = computed(() => props.line.row);
  const legacy = computed(() => sourceOf(row.value) === 'LEGACY');
  const outcome = computed(() => outcomeView(row.value));
  const code = computed(() => answerCode(row.value));
  const reason = computed(() => row.value.errorCode || (row.value.status ? '' : code.value));
  const caller = computed(() => callerOf(row.value, props.names));
  const address = computed(() => addressOf(row.value));
  const object = computed(() => objectOf(row.value));
  const detail = computed(() => detailOf(row.value));
  const highlight = computed(() => detailHighlight(row.value));
  const average = computed(() => props.line.durationMs / props.line.calls);
  const period = computed(() => {
    const [from, to] = [formatDateTime(props.line.firstAt), formatDateTime(props.line.lastAt)];
    return from === to ? to : `${from} — ${to}`;
  });
  /** 旧记录没有计时；还没有结果的调用也没有 */
  const timed = computed(() => !legacy.value && row.value.outcome !== 'REQUESTED');
  const meaning = computed(() => {
    if (row.value.outcome === 'REQUESTED' && !legacy.value) {
      return row.value.running
        ? t('结束后会补上结果。')
        : t('执行过程中服务停了，结果不明。');
    }
    return codeMeaning(row.value.errorCode);
  });
</script>

<template>
  <li class="call" :class="{ 'is-open': open }">
    <button type="button" class="call__row" :aria-expanded="open" @click="$emit('toggle')">
      <time class="call__time" :datetime="line.lastAt" :title="formatDateTime(line.lastAt)">
        {{ clock(line.lastAt) }}
      </time>
      <span class="call__outcome" :class="`tone-${outcome.tone}`" :title="outcome.label">
        <i /><span>{{ outcome.label }}</span>
      </span>
      <span class="call__what">
        <span class="call__action">
          <b>{{ actionLabel(row.action) }}</b>
          <span v-if="object.text" class="call__object" :title="object.full">{{ object.text }}</span>
          <span v-if="line.calls > 1" class="call__count">× {{ formatNumber(line.calls) }}</span>
        </span>
        <span class="call__api">
          <code v-if="row.operation">{{ row.operation }}</code>
          <span v-if="highlight || detail.text">{{ highlight || detail.text }}</span>
        </span>
      </span>
      <span class="call__caller">
        <span :title="caller.full">
          <em v-if="caller.plugin">{{ t('插件') }}</em>{{ caller.name }}
        </span>
        <small v-if="address" :title="address">{{ address }}</small>
      </span>
      <span class="call__answer">
        <code v-if="code" :class="`tone-${outcome.tone}`" :title="code">{{ code }}</code>
        <small v-if="timed">
          {{ line.calls > 1 ? t('平均 {p0}', { p0: formatDuration(average) }) : formatDuration(average) }}
        </small>
      </span>
      <el-icon class="call__chevron"><ArrowRight /></el-icon>
    </button>

    <dl v-if="open" class="call__details">
      <dt>{{ t('时间') }}</dt>
      <dd>{{ line.calls > 1 ? period : formatDateTime(line.lastAt) }}</dd>
      <template v-if="line.calls > 1">
        <dt>{{ t('次数') }}</dt>
        <dd>{{ formatNumber(line.calls) }}</dd>
      </template>
      <template v-if="line.rows.length > 1">
        <dt>{{ t('各条记录') }}</dt>
        <dd class="call__records">
          <span v-for="item in line.rows" :key="item.id">
            {{ clock(item.at) }}<small v-if="(item.calls ?? 1) > 1"> × {{ formatNumber(item.calls ?? 1) }}</small>
          </span>
        </dd>
      </template>
      <dt>{{ t('调用方') }}</dt>
      <dd>
        {{ caller.name }}
        <code v-if="caller.full && caller.full !== caller.name">{{ caller.full }}</code>
      </dd>
      <template v-if="address">
        <dt>{{ t('来源地址') }}</dt>
        <dd>{{ address }}</dd>
      </template>
      <template v-if="row.operation">
        <dt>{{ t('接口') }}</dt>
        <dd><code>{{ row.operation }}</code></dd>
      </template>
      <template v-if="object.full">
        <dt>{{ t('对象') }}</dt>
        <dd><code>{{ object.full }}</code></dd>
      </template>
      <dt>{{ t('结果') }}</dt>
      <dd>
        {{ outcome.label }}
        <code v-if="row.status">HTTP {{ row.status }}</code>
        <code v-if="reason">{{ reason }}</code>
        <span v-if="meaning" class="call__meaning">{{ meaning }}</span>
      </dd>
      <template v-if="timed">
        <dt>{{ t('耗时') }}</dt>
        <dd>
          <template v-if="line.calls > 1">
            {{
              t('平均 {p0}，最长 {p1}', {
                p0: formatDuration(average),
                p1: formatDuration(line.maxDurationMs),
              })
            }}
          </template>
          <template v-else>{{ formatDuration(line.durationMs) }}</template>
        </dd>
      </template>
      <template v-for="pair in detail.pairs" :key="pair.name">
        <dt>{{ pair.label }}</dt>
        <dd>{{ pair.value }}</dd>
      </template>
      <template v-if="detail.text">
        <dt>{{ t('备注') }}</dt>
        <dd>{{ detail.text }}</dd>
      </template>
      <template v-if="row.callId && line.rows.length === 1">
        <dt>{{ t('调用编号') }}</dt>
        <dd><code>{{ row.callId }}</code></dd>
      </template>
    </dl>
  </li>
</template>

<style scoped lang="scss">
  .call {
    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &.is-open {
      background: color-mix(in srgb, var(--kp-primary) 3%, transparent);
    }

    &__row {
      display: grid;
      grid-template-columns: 60px 76px minmax(0, 1fr) minmax(136px, 0.3fr) 92px 14px;
      align-items: center;
      column-gap: 14px;
      width: 100%;
      padding: 10px 18px;
      border: 0;
      font: inherit;
      font-size: 13px;
      text-align: left;
      color: var(--kp-text-secondary);
      background: none;
      cursor: pointer;

      &:hover {
        background: color-mix(in srgb, var(--kp-primary) 4%, transparent);
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: -2px;
      }
    }

    &__time {
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__outcome {
      display: inline-flex;
      align-items: center;
      gap: 7px;
      min-width: 0;
      font-size: 12.5px;

      span {
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      i {
        flex: 0 0 auto;
        width: 8px;
        height: 8px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.tone-success i {
        background: var(--kp-success);
      }

      &.tone-info i {
        background: var(--kp-primary);
      }

      &.tone-warning {
        color: var(--el-color-warning);

        i {
          background: var(--kp-warning);
        }
      }

      &.tone-danger {
        color: var(--el-color-danger);

        i {
          background: var(--kp-danger);
        }
      }
    }

    &__what {
      display: flex;
      flex-direction: column;
      gap: 3px;
      min-width: 0;
    }

    &__action {
      display: flex;
      align-items: baseline;
      gap: 8px;
      min-width: 0;

      b {
        flex: 0 0 auto;
        font-size: 13.5px;
        font-weight: 600;
        color: var(--kp-text);
      }
    }

    &__object {
      overflow: hidden;
      min-width: 0;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__count {
      flex: 0 0 auto;
      padding: 0 7px;
      border-radius: 999px;
      font-size: 11.5px;
      line-height: 18px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &__api {
      display: flex;
      align-items: baseline;
      gap: 10px;
      min-width: 0;
      font-size: 12px;
      color: var(--kp-text-muted);

      code {
        flex: 0 1 auto;
        overflow: hidden;
        font-size: 11.5px;
        color: var(--kp-text-secondary);
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      span {
        flex: 1 1 0;
        overflow: hidden;
        min-width: 0;
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    &__caller {
      display: flex;
      flex-direction: column;
      gap: 2px;
      min-width: 0;

      span,
      small {
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      em {
        margin-right: 6px;
        padding: 0 5px;
        border-radius: 4px;
        font-size: 11px;
        font-style: normal;
        line-height: 17px;
        color: var(--kp-text-secondary);
        background: color-mix(in srgb, var(--kp-text-muted) 15%, transparent);
      }

      small {
        font-size: 11.5px;
        color: var(--kp-text-muted);
      }
    }

    &__answer {
      display: flex;
      flex-direction: column;
      align-items: flex-end;
      gap: 2px;
      min-width: 0;

      code {
        overflow: hidden;
        max-width: 100%;
        font-size: 12px;
        color: var(--kp-text-secondary);
        text-overflow: ellipsis;
        white-space: nowrap;

        &.tone-warning {
          color: var(--el-color-warning);
        }

        &.tone-danger {
          color: var(--el-color-danger);
        }
      }

      small {
        font-size: 11.5px;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text-muted);
        white-space: nowrap;
      }
    }

    &__chevron {
      font-size: 12px;
      color: var(--kp-text-muted);
      transition: transform 0.16s ease;
    }

    &.is-open &__chevron {
      transform: rotate(90deg);
    }

    &__details {
      display: grid;
      grid-template-columns: max-content minmax(0, 1fr);
      gap: 7px 18px;
      margin: 0;
      padding: 4px 18px 16px 94px;
      font-size: 12.5px;

      dt {
        color: var(--kp-text-muted);
      }

      dd {
        display: flex;
        flex-wrap: wrap;
        align-items: baseline;
        gap: 2px 10px;
        margin: 0;
        color: var(--kp-text);
        overflow-wrap: anywhere;
      }

      code {
        font-size: 12px;
        color: var(--kp-text-secondary);
        overflow-wrap: anywhere;
      }

      small {
        color: var(--kp-text-muted);
      }
    }

    &__meaning {
      color: var(--kp-text-secondary);
    }

    /* 一天里可以有上百条，多了就在这一格里滚 */
    &__records {
      max-height: 118px;
      overflow-y: auto;
      font-variant-numeric: tabular-nums;
    }
  }

  @container plugin-audit (max-width: 720px) {
    .call__row {
      grid-template-columns: 60px 76px minmax(0, 1fr) auto 14px;
      grid-template-areas:
        'time outcome what answer chevron'
        'caller caller what answer chevron';
      row-gap: 3px;
    }

    .call__time {
      grid-area: time;
    }

    .call__outcome {
      grid-area: outcome;
    }

    .call__what {
      grid-area: what;
    }

    .call__caller {
      grid-area: caller;
      flex-direction: row;
      gap: 8px;
      align-items: baseline;
    }

    /* 一行放不下时缩短地址，名字留全 */
    .call__caller > span {
      flex: 0 0 auto;
      max-width: 100%;
    }

    .call__caller > small {
      min-width: 0;
    }

    .call__answer {
      grid-area: answer;
      max-width: 116px;
    }

    .call__chevron {
      grid-area: chevron;
    }
  }

  @container plugin-audit (max-width: 520px) {
    .call__row {
      grid-template-columns: auto minmax(0, 1fr) auto 14px;
      grid-template-areas:
        'outcome time answer chevron'
        'what what what what'
        'caller caller caller caller';
      row-gap: 6px;
      padding: 12px 16px;
    }

    .call__action,
    .call__api {
      flex-wrap: wrap;
      gap: 2px 8px;
    }

    .call__object,
    .call__api code,
    .call__api span {
      white-space: normal;
      overflow-wrap: anywhere;
    }

    .call__api span {
      flex: 0 1 auto;
    }

    .call__caller {
      flex-wrap: wrap;
      gap: 2px 10px;
    }

    .call__answer {
      flex-direction: row;
      align-items: baseline;
      gap: 8px;
      max-width: none;
    }

    .call__details {
      padding: 2px 16px 14px;
    }
  }
</style>
