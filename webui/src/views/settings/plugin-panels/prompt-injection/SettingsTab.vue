<script setup lang="ts">
  /**
   * 设置：时区（时间窗口和日期时间变量用）、统计的重置，以及几条影响判断的事实（计费、宿主的字节预算、不覆盖的入口）。
   * 总开关在页面顶部的总览里。
   */
  import { computed, ref, watch } from 'vue';
  import { ElMessage } from 'element-plus';
  import { Check, RefreshLeft } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { formatDateTime, formatNumber } from '@/utils/format';
  import SectionHead from './SectionHead.vue';
  import { formatBytes, isKnownTimezone, timezoneChoices } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const panel = useInjectionPanel();
  const state = computed(() => panel.state.value);

  const zone = ref(state.value?.timezone ?? '');
  watch(
    () => state.value?.timezone,
    (value) => {
      zone.value = value ?? '';
    },
  );

  const zones = computed(() => timezoneChoices(zone.value));
  /** 变量名带着花括号，不能写在模板的插值里，放在脚本里取 */
  const zoneHint = computed(() => t('时间窗口，以及 {{date}}、{{time}} 这类变量按这个时区计算。'));
  const changed = computed(() => zone.value.trim() !== (state.value?.timezone ?? ''));

  async function saveZone() {
    const value = zone.value.trim();
    if (!isKnownTimezone(value)) {
      ElMessage.warning(t('不认识这个时区：{p0}', { p0: value || '—' }));
      return;
    }
    await panel.setTimezone(value);
  }
</script>

<template>
  <section v-if="state" class="settings" :aria-label="t('设置')">
    <SectionHead :title="t('设置')" />

    <div class="settings__card surface-card">
      <div class="row">
        <div class="row__text">
          <strong>{{ t('时区') }}</strong>
          <small>{{ zoneHint }}</small>
        </div>
        <div class="row__control">
          <el-select
            v-model="zone"
            filterable
            allow-create
            default-first-option
            class="settings__zone"
          >
            <el-option v-for="item in zones" :key="item" :value="item" :label="item" />
          </el-select>
          <el-button
            type="primary"
            :icon="Check"
            :disabled="!changed"
            :loading="panel.isBusy('timezone')"
            @click="saveZone"
          >
            {{ t('保存') }}
          </el-button>
        </div>
      </div>

      <div class="row">
        <div class="row__text">
          <strong>{{ t('统计') }}</strong>
          <small>
            {{
              t('已统计 {p0} 次请求，自 {p1} 起。', {
                p0: formatNumber(state.totals.requests),
                p1: formatDateTime(state.totals.since),
              })
            }}
          </small>
        </div>
        <div class="row__control">
          <el-button
            :icon="RefreshLeft"
            :loading="panel.isBusy('stats')"
            @click="panel.resetStats()"
          >
            {{ t('重置统计') }}
          </el-button>
        </div>
      </div>
    </div>

    <ul class="settings__facts surface-card">
      <li>{{ t('注入的文字随请求一起发给上游，计入这次请求的 token。') }}</li>
      <li>
        {{
          t('宿主限制一次请求里所有注入合计不超过 {p0}；超出的规则整段跳过，不会被截断。', {
            p0: formatBytes(state.host.maxBytes || 65536),
          })
        }}
      </li>
      <li>
        {{
          t('这些入口不会注入：/v1/responses 和控制台里的鲸鱼助手。')
        }}
      </li>
      <li v-if="state.version">{{ t('插件版本 {p0}', { p0: state.version }) }}</li>
    </ul>
  </section>
</template>

<style scoped lang="scss">
  .settings {
    min-width: 0;

    &__card {
      padding: 4px 18px;
    }

    &__zone {
      width: min(200px, 100%);
    }

    &__facts {
      margin: 14px 0 0;
      padding: 12px 18px 12px 34px;
      font-size: 12.5px;
      line-height: 1.7;
      color: var(--kp-text-muted);

      li + li {
        margin-top: 4px;
      }
    }
  }

  .row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px 16px;
    min-height: 56px;
    padding: 10px 0;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__text {
      display: flex;
      flex: 1 1 200px;
      flex-direction: column;
      gap: 2px;
      min-width: 0;

      strong {
        font-size: 14px;
        font-weight: 500;
        color: var(--kp-text);
      }

      small {
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__control {
      display: flex;
      flex: 0 1 auto;
      flex-wrap: wrap;
      align-items: center;
      gap: 10px;

      .el-button {
        margin: 0;
      }
    }
  }
</style>
