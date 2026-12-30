<script setup lang="ts">
  /**
   * 设置：自动同步模型的开关和间隔、令牌到期前多久开始刷新、登录用的出口代理通道，另有单独一组「隐私」
   * （是否允许上游把请求内容用于模型优化，默认关）。保存即生效，不需要重载插件。
   * 先在这里按插件的范围校验，插件那边报的字段错误（ok:false 的 field）落到对应的表单项上。
   * 页面轮询到新值时，没有未保存的修改才跟着变，免得在输入的时候被覆盖。
   */
  import { computed, onMounted, reactive, ref, watch } from 'vue';
  import { ElMessage } from 'element-plus';
  import { Check } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { isFailure, type WorkBuddySettings } from '@/api/workbuddy';
  import WbSectionHead from './WbSectionHead.vue';
  import {
    DEFAULT_SETTINGS,
    SETTINGS_LIMITS,
    failureText,
    formatMinutes,
    settingsEqual,
    settingsFieldOf,
    validateSettings,
    type SettingsErrors,
    type SettingsField,
  } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  interface Draft {
    autoSync: boolean;
    syncIntervalMinutes: number | undefined;
    refreshAheadMinutes: number | undefined;
    loginProxyChannelId: string;
    allowDataUse: boolean;
  }

  const panel = useWorkBuddyPanel();
  const saved = computed<WorkBuddySettings>(() => panel.state.value?.settings ?? DEFAULT_SETTINGS);

  const draft = reactive<Draft>({ ...saved.value });
  const errors = ref<SettingsErrors>({});
  const saving = computed(() => panel.isBusy('settings'));

  function asSettings(value: Draft): WorkBuddySettings {
    return {
      autoSync: value.autoSync,
      syncIntervalMinutes: value.syncIntervalMinutes ?? Number.NaN,
      refreshAheadMinutes: value.refreshAheadMinutes ?? Number.NaN,
      loginProxyChannelId:
        typeof value.loginProxyChannelId === 'string' ? value.loginProxyChannelId : '',
      allowDataUse: value.allowDataUse === true,
    };
  }

  const dirty = computed(() => !settingsEqual(asSettings(draft), saved.value));

  watch(saved, (next, previous) => {
    // 没有未保存的修改（草稿和上一版一样）时，跟着插件那边的新值走
    if (settingsEqual(asSettings(draft), previous)) {
      Object.assign(draft, next);
      errors.value = {};
    }
  });

  function clear(field: SettingsField) {
    if (errors.value[field]) errors.value = { ...errors.value, [field]: undefined };
  }

  function reset() {
    Object.assign(draft, saved.value);
    errors.value = {};
  }

  async function save() {
    const { value, errors: found } = validateSettings(draft);
    errors.value = found;
    if (!value) return;
    const response = await panel.saveSettings(value);
    if (!response) return;
    if (isFailure(response)) {
      const field = settingsFieldOf(response.field);
      if (field) errors.value = { [field]: failureText(response) };
      else ElMessage.error(failureText(response));
      return;
    }
    // 插件回显的是它存下来的值（比如 UUID 规整成小写）：草稿对齐到它，「保存」才不会还亮着
    Object.assign(draft, saved.value);
    errors.value = {};
  }

  /** 「分钟」，一小时以上再补一个好读的写法：分钟 · 6 小时 */
  const unit = (minutes: number | undefined) =>
    minutes && minutes >= 60 ? `${t('分钟')} · ${formatMinutes(minutes)}` : t('分钟');

  const interval = SETTINGS_LIMITS.syncIntervalMinutes;
  const ahead = SETTINGS_LIMITS.refreshAheadMinutes;

  onMounted(() => {
    // 已经设了通道时先读通道列表，下拉框里才显示名称而不是 ID
    if (saved.value.loginProxyChannelId) void panel.loadChannels();
  });
</script>

<template>
  <section class="settings" :aria-label="t('设置')">
    <WbSectionHead :title="t('设置')">
      <el-button v-if="dirty" :disabled="saving" @click="reset">{{ t('还原') }}</el-button>
      <el-button type="primary" :icon="Check" :loading="saving" :disabled="!dirty" @click="save">
        {{ t('保存') }}
      </el-button>
    </WbSectionHead>

    <form class="settings__form" novalidate @submit.prevent="save">
      <div class="settings__card surface-card">
        <div class="row">
          <div class="row__text">
            <strong>{{ t('自动同步模型') }}</strong>
            <small>{{ t('按间隔从上游拉取模型目录，补进没登记过的模型。') }}</small>
          </div>
          <div class="row__control">
            <el-switch v-model="draft.autoSync" :aria-label="t('自动同步模型')" />
          </div>
        </div>

        <div class="row">
          <div class="row__text">
            <strong>{{ t('同步间隔') }}</strong>
            <small>{{ t('{p0} 到 {p1} 分钟', { p0: interval.min, p1: interval.max }) }}</small>
            <small v-if="errors.syncIntervalMinutes" class="row__error" role="alert">
              {{ errors.syncIntervalMinutes }}
            </small>
          </div>
          <div class="row__control">
            <el-input-number
              v-model="draft.syncIntervalMinutes"
              :min="interval.min"
              :max="interval.max"
              :step="15"
              :step-strictly="false"
              :precision="0"
              :disabled="!draft.autoSync"
              controls-position="right"
              :aria-label="t('同步间隔')"
              @change="clear('syncIntervalMinutes')"
            />
            <span class="row__unit">{{ unit(draft.syncIntervalMinutes) }}</span>
          </div>
        </div>

        <div class="row">
          <div class="row__text">
            <strong>{{ t('提前刷新令牌') }}</strong>
            <small>
              {{
                t('令牌到期前这么久开始刷新（{p0} 到 {p1} 分钟）', { p0: ahead.min, p1: ahead.max })
              }}
            </small>
            <small v-if="errors.refreshAheadMinutes" class="row__error" role="alert">
              {{ errors.refreshAheadMinutes }}
            </small>
          </div>
          <div class="row__control">
            <el-input-number
              v-model="draft.refreshAheadMinutes"
              :min="ahead.min"
              :max="ahead.max"
              :step="5"
              :precision="0"
              controls-position="right"
              :aria-label="t('提前刷新令牌')"
              @change="clear('refreshAheadMinutes')"
            />
            <span class="row__unit">{{ unit(draft.refreshAheadMinutes) }}</span>
          </div>
        </div>

        <div class="row">
          <div class="row__text">
            <strong>{{ t('登录用的出口代理') }}</strong>
            <small>{{ t('登录时走的代理通道；留空直连。') }}</small>
            <small v-if="errors.loginProxyChannelId" class="row__error" role="alert">
              {{ errors.loginProxyChannelId }}
            </small>
          </div>
          <div class="row__control">
            <el-select
              v-model="draft.loginProxyChannelId"
              class="settings__channel"
              filterable
              allow-create
              default-first-option
              clearable
              :placeholder="t('留空表示直连')"
              :aria-label="t('登录用的出口代理')"
              @visible-change="(open: boolean) => open && panel.loadChannels()"
              @change="clear('loginProxyChannelId')"
            >
              <el-option
                v-for="channel in panel.channels.value"
                :key="channel.value"
                :value="channel.value"
                :label="channel.label"
              />
            </el-select>
          </div>
        </div>
      </div>

      <div
        class="privacy"
        :class="{ 'is-on': draft.allowDataUse }"
        role="group"
        aria-labelledby="wb-privacy-title"
      >
        <h4 id="wb-privacy-title" class="privacy__title">{{ t('隐私') }}</h4>
        <div class="settings__card surface-card">
          <div class="row">
            <div class="row__text">
              <strong>{{ t('允许 WorkBuddy 将请求用于模型优化') }}</strong>
              <small>
                {{
                  t(
                    '打开后，所有用户的请求内容都会交给上游用于模型优化；涉及隐私，没想清楚请保持关闭。',
                  )
                }}
              </small>
              <small v-if="errors.allowDataUse" class="row__error" role="alert">
                {{ errors.allowDataUse }}
              </small>
            </div>
            <div class="row__control">
              <el-switch
                v-model="draft.allowDataUse"
                :aria-label="t('允许 WorkBuddy 将请求用于模型优化')"
                @change="clear('allowDataUse')"
              />
            </div>
          </div>
        </div>
      </div>
    </form>
  </section>
</template>

<style scoped lang="scss">
  .settings {
    min-width: 0;

    &__form {
      display: flex;
      flex-direction: column;
      gap: 14px;
    }

    &__card {
      padding: 4px 18px;
    }

    &__channel {
      width: 320px;
      max-width: 100%;
    }
  }

  /* 隐私单独成组，开着的时候整张卡片带警示色，一眼看得出它是开的 */
  .privacy {
    min-width: 0;

    &__title {
      margin: 0 0 6px 2px;
      font-size: 12.5px;
      font-weight: 600;
      color: var(--kp-text-muted);
    }

    &.is-on .surface-card {
      border-color: color-mix(in srgb, var(--kp-warning) 60%, var(--el-border-color));
      background: color-mix(in srgb, var(--kp-warning) 8%, var(--kp-surface-strong));
    }

    &.is-on &__title {
      color: var(--el-color-warning);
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
      flex: 1 1 220px;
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
        line-height: 1.5;
        color: var(--kp-text-muted);
      }
    }

    &__error {
      color: var(--el-color-danger) !important;
    }

    &__control {
      display: flex;
      flex: 0 1 auto;
      flex-wrap: wrap;
      align-items: center;
      gap: 10px;
      max-width: 100%;

      :deep(.el-input-number) {
        width: 150px;
      }
    }

    &__unit {
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-secondary);
    }
  }
</style>
