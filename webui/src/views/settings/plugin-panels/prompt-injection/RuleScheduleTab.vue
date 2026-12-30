<script setup lang="ts">
  /**
   * 规则编辑器「生效条件」页：什么时候生效、对多大比例的请求生效。时间窗口按「设置」里的时区解释；
   * 灰度按 API Key 稳定分流，同一个 Key 要么一直命中要么一直不命中，没有 Key 的请求随机。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import { ALL_DAYS, weekdayLabel } from './promptInjectionMeta';
  import { useRuleEditor } from './ruleEditorContext';

  const { form, errors, timezone } = useRuleEditor();

  const schedule = computed(() => form.value.schedule);

  function toggleDay(day: number) {
    const days = schedule.value.days;
    schedule.value.days = (
      days.includes(day) ? days.filter((item) => item !== day) : [...days, day]
    ).sort((a, b) => a - b);
  }

  function setDays(days: number[]) {
    schedule.value.days = days;
  }

  /** 每半小时一个选项；也可以直接输入别的 HH:mm */
  const clockOptions = Array.from({ length: 48 }, (_, index) => {
    const hour = String(Math.floor(index / 2)).padStart(2, '0');
    return `${hour}:${index % 2 ? '30' : '00'}`;
  });

  function clear(field: string) {
    delete errors.value[field];
  }
</script>

<template>
  <div class="schedule-tab">
    <section class="block">
      <div class="block__head">
        <div>
          <strong>{{ t('限定生效时间') }}</strong>
          <small>{{ t('关闭时，规则全天候生效。') }}</small>
        </div>
        <el-switch
          v-model="schedule.enabled"
          :aria-label="t('限定生效时间')"
          @change="clear('schedule.days')"
        />
      </div>

      <div v-if="schedule.enabled" class="block__body">
        <el-form-item :label="t('星期')" :error="errors['schedule.days']">
          <div class="pills" role="group" :aria-label="t('星期')">
            <button
              v-for="day in ALL_DAYS"
              :key="day"
              type="button"
              class="pill"
              :class="{ 'is-on': schedule.days.includes(day) }"
              :aria-pressed="schedule.days.includes(day)"
              @click="toggleDay(day)"
            >
              {{ weekdayLabel(day) }}
            </button>
          </div>
          <div class="quick">
            <button type="button" class="link" @click="setDays([1, 2, 3, 4, 5])">
              {{ t('工作日') }}
            </button>
            <button type="button" class="link" @click="setDays([6, 7])">{{ t('周末') }}</button>
            <button type="button" class="link" @click="setDays([])">{{ t('每天') }}</button>
          </div>
        </el-form-item>

        <div class="range">
          <el-form-item :label="t('每天从')" :error="errors['schedule.from']">
            <el-select
              v-model="schedule.from"
              filterable
              allow-create
              clearable
              default-first-option
              :placeholder="t('全天')"
              @change="clear('schedule.from')"
            >
              <el-option v-for="clock in clockOptions" :key="clock" :value="clock" :label="clock" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('到')" :error="errors['schedule.to']">
            <el-select
              v-model="schedule.to"
              filterable
              allow-create
              clearable
              default-first-option
              :placeholder="t('全天')"
              @change="clear('schedule.to')"
            >
              <el-option v-for="clock in clockOptions" :key="clock" :value="clock" :label="clock" />
            </el-select>
          </el-form-item>
        </div>
        <p class="hint">
          {{ t('起始晚于结束表示跨午夜，例如 22:00 到 06:00。起止都留空 = 全天。') }}
        </p>

        <div class="range">
          <el-form-item :label="t('开始日期')" :error="errors['schedule.startAt']">
            <el-date-picker
              v-model="schedule.startAt"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm"
              format="YYYY-MM-DD HH:mm"
              :placeholder="t('不限')"
              @change="clear('schedule.startAt')"
            />
          </el-form-item>
          <el-form-item :label="t('结束日期')" :error="errors['schedule.endAt']">
            <el-date-picker
              v-model="schedule.endAt"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm"
              format="YYYY-MM-DD HH:mm"
              :placeholder="t('不限')"
              @change="clear('schedule.endAt')"
            />
          </el-form-item>
        </div>
        <p class="hint">
          {{ t('按「设置」里的时区解释：{p0}。', { p0: timezone || t('服务器默认时区') }) }}
        </p>
      </div>
    </section>

    <section class="block">
      <div class="block__head">
        <div>
          <strong>{{ t('灰度比例') }}</strong>
          <small>{{ t('只让这个比例的请求命中，其余原样转发。') }}</small>
        </div>
      </div>
      <div class="block__body">
        <el-form-item :error="errors.rollout">
          <div class="rollout">
            <el-slider
              v-model="form.rollout"
              :min="1"
              :max="100"
              :step="1"
              :aria-label="t('灰度比例')"
              @change="clear('rollout')"
            />
            <el-input-number
              v-model="form.rollout"
              :min="1"
              :max="100"
              :step="1"
              :value-on-clear="100"
              controls-position="right"
              :aria-label="t('灰度比例')"
              @change="clear('rollout')"
            />
            <span class="rollout__unit">%</span>
          </div>
        </el-form-item>
        <p class="hint">
          {{
            t(
              '有 API Key 的请求按 Key 稳定分流：同一个 Key 要么一直命中，要么一直不命中；没有 Key 的请求随机。',
            )
          }}
        </p>
      </div>
    </section>
  </div>
</template>

<style scoped lang="scss">
  .schedule-tab {
    display: flex;
    flex-direction: column;
    gap: 14px;

    :deep(.el-form-item) {
      margin-bottom: 12px;
    }

    :deep(.el-select),
    :deep(.el-date-editor.el-input) {
      width: 100%;
    }

    :deep(.el-form-item__content) {
      flex-direction: column;
      align-items: stretch;
      gap: 6px;
    }
  }

  .block {
    padding: 14px 16px 4px;
    border: 1px solid var(--el-border-color);
    border-radius: 8px;
    background: var(--kp-surface);

    &__head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
      padding-bottom: 12px;

      > div {
        display: flex;
        flex-direction: column;
        gap: 2px;
        min-width: 0;
      }

      strong {
        font-size: 14px;
        color: var(--kp-text);
      }

      small {
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__body {
      padding-top: 12px;
      border-top: 1px solid var(--kp-divider);
    }
  }

  .range {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
    column-gap: 16px;
  }

  .hint {
    margin: -4px 0 12px;
    font-size: 12px;
    line-height: 1.55;
    color: var(--kp-text-muted);
  }

  .pills {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }

  .pill {
    min-width: 44px;
    height: 30px;
    padding: 0 12px;
    border: 1px solid var(--el-border-color);
    border-radius: 999px;
    font: inherit;
    font-size: 13px;
    color: var(--kp-text-secondary);
    background: var(--kp-surface);
    cursor: pointer;
    transition:
      color 0.16s ease,
      border-color 0.16s ease,
      background-color 0.16s ease;

    &:hover {
      color: var(--kp-text);
      border-color: color-mix(in srgb, var(--kp-primary) 45%, var(--el-border-color));
    }

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 2px;
    }

    &.is-on {
      font-weight: 600;
      color: var(--kp-primary);
      border-color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }
  }

  .quick {
    display: flex;
    gap: 14px;
  }

  .link {
    padding: 0;
    border: 0;
    font: inherit;
    font-size: 12.5px;
    color: var(--kp-text-muted);
    background: none;
    cursor: pointer;

    &:hover,
    &:focus-visible {
      color: var(--kp-primary);
      text-decoration: underline;
    }
  }

  .rollout {
    display: flex;
    align-items: center;
    gap: 14px;

    .el-slider {
      flex: 1 1 auto;
      margin: 0 6px;
    }

    .el-input-number {
      flex: 0 0 112px;
    }

    &__unit {
      margin-left: -8px;
      font-size: 13px;
      color: var(--kp-text-muted);
    }
  }
</style>
