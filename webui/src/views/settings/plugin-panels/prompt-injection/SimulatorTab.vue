<script setup lang="ts">
  /**
   * 试一试：假装有一个请求（协议、模型、Key、客户端、流式、工具、客户端自己的 system 和用户消息），
   * 让插件按真实规则判定每条规则命中与否，并用宿主真实的合并代码算出最后发出去的 system 和用户消息。
   * 不发请求、不记统计。左边是请求，右边是结果。
   */
  import { computed, onMounted, reactive, ref } from 'vue';
  import { CircleCheck, CircleClose, VideoPlay, WarningFilled } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import {
    isFailure,
    type InjectionProtocol,
    type SimulateRequest,
    type SimulateResult,
  } from '@/api/promptInjection';
  import SectionHead from './SectionHead.vue';
  import SegmentedPrompt from './SegmentedPrompt.vue';
  import {
    AGENT_PRESETS,
    PROTOCOLS,
    defaultPath,
    formatBytes,
    formatTokens,
    missReasonLabel,
    modelForProtocol,
    modelGroups,
    protocolLabel,
    segmentTone,
    skipReasonLabel,
  } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const panel = useInjectionPanel();

  const form = reactive<SimulateRequest>({
    protocol: 'openai',
    model: panel.models.value[0]?.id ?? 'gpt-4o',
    keyId: '',
    userAgent: '',
    path: '',
    streaming: false,
    hasTools: false,
    system: '',
    user: t('你好，请介绍一下你自己。'),
    at: '',
  });

  const running = ref(false);
  const result = ref<SimulateResult | null>(null);
  const failure = ref('');

  const groups = computed(() => modelGroups(panel.models.value));
  const keyOptions = computed(() =>
    panel.keys.value.map((key) => ({ value: key.keyId, label: panel.keyLabel(key.keyId) })),
  );
  const ruleIds = computed(() => panel.rules.value.map((rule) => rule.id));
  const pathPlaceholder = computed(() => defaultPath(form.protocol, form.model));

  function setProtocol(protocol: InjectionProtocol) {
    form.protocol = protocol;
    form.model = modelForProtocol(panel.models.value, protocol, form.model);
  }

  async function run() {
    if (running.value) return;
    running.value = true;
    failure.value = '';
    try {
      const response = await panel.client.simulate({ ...form });
      if (isFailure(response)) {
        failure.value = response.message;
        return;
      }
      result.value = response;
    } catch {
      /* 请求失败时全局拦截器已经提示 */
    } finally {
      running.value = false;
    }
  }

  onMounted(() => {
    if (panel.rules.value.length) void run();
  });

  interface Row {
    id: string;
    name: string;
    tone: number;
    state: 'applied' | 'matched' | 'skipped' | 'missed';
    text: string;
  }

  /** 每条规则一行：宿主真的加进去了、命中但宿主跳过了、命中（没有预览服务，不知道宿主怎么处理）、没命中 */
  const rows = computed<Row[]>(() =>
    (result.value?.rules ?? []).map((verdict) => {
      const tone = segmentTone(ruleIds.value, verdict.id);
      if (!verdict.matched) {
        return {
          id: verdict.id,
          name: verdict.name,
          tone,
          // 条件都符合、只是前面的规则已经注入了同一段文字：用提醒的样式，别和「没命中」混在一起
          state: verdict.reason === 'duplicate' ? 'skipped' : 'missed',
          text: missReasonLabel(verdict.reason, verdict.reasonText),
        };
      }
      if (verdict.hostReason) {
        return {
          id: verdict.id,
          name: verdict.name,
          tone,
          state: 'skipped',
          text: t('命中，但宿主跳过：{p0}', { p0: skipReasonLabel(verdict.hostReason) }),
        };
      }
      return {
        id: verdict.id,
        name: verdict.name,
        tone,
        state: verdict.hostApplied ? 'applied' : 'matched',
        text: verdict.hostApplied ? t('已注入') : t('命中'),
      };
    }),
  );
</script>

<template>
  <section class="sim" :aria-label="t('试一试')">
    <SectionHead :title="t('试一试')">
      <el-button type="primary" :icon="VideoPlay" :loading="running" @click="run">
        {{ t('运行') }}
      </el-button>
    </SectionHead>

    <div class="sim__layout">
      <el-form label-position="top" class="sim__form surface-card" @submit.prevent="run">
        <el-form-item :label="t('协议')">
          <div class="sim__pills" role="group" :aria-label="t('协议')">
            <button
              v-for="protocol in PROTOCOLS"
              :key="protocol"
              type="button"
              class="sim__pill"
              :class="{ 'is-on': form.protocol === protocol }"
              :aria-pressed="form.protocol === protocol"
              @click="setProtocol(protocol)"
            >
              {{ protocolLabel(protocol) }}
            </button>
          </div>
        </el-form-item>

        <el-form-item :label="t('模型')">
          <el-select v-model="form.model" filterable allow-create default-first-option>
            <el-option-group v-for="group in groups" :key="group.provider" :label="group.provider">
              <el-option
                v-for="model in group.options"
                :key="model.id"
                :value="model.id"
                :label="model.id"
              />
            </el-option-group>
          </el-select>
        </el-form-item>

        <el-form-item :label="t('API Key')">
          <el-select v-model="form.keyId" clearable filterable :placeholder="t('不指定')">
            <el-option
              v-for="key in keyOptions"
              :key="key.value"
              :value="key.value"
              :label="key.label"
            />
          </el-select>
        </el-form-item>

        <el-form-item :label="t('客户端（User-Agent）')">
          <el-select
            v-model="form.userAgent"
            clearable
            filterable
            allow-create
            default-first-option
            :placeholder="t('不指定')"
          >
            <el-option
              v-for="preset in AGENT_PRESETS"
              :key="preset.label"
              :value="preset.sample"
              :label="preset.label"
            >
              <span class="sim__agent">
                <span>{{ preset.label }}</span>
                <small>{{ preset.sample }}</small>
              </span>
            </el-option>
          </el-select>
        </el-form-item>

        <el-form-item :label="t('请求路径')">
          <el-input v-model="form.path" :placeholder="pathPlaceholder" />
        </el-form-item>

        <div class="sim__switches">
          <label class="sim__switch">
            <span>{{ t('流式') }}</span>
            <el-switch v-model="form.streaming" :aria-label="t('流式')" />
          </label>
          <label class="sim__switch">
            <span>{{ t('带工具') }}</span>
            <el-switch v-model="form.hasTools" :aria-label="t('带工具')" />
          </label>
        </div>

        <el-form-item :label="t('客户端自己的 system')">
          <el-input
            v-model="form.system"
            type="textarea"
            :autosize="{ minRows: 2, maxRows: 6 }"
            :placeholder="t('留空 = 客户端没有 system')"
          />
        </el-form-item>

        <el-form-item :label="t('用户消息')">
          <el-input v-model="form.user" type="textarea" :autosize="{ minRows: 2, maxRows: 6 }" />
        </el-form-item>

        <el-form-item :label="t('模拟时间')">
          <el-date-picker
            v-model="form.at"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm"
            format="YYYY-MM-DD HH:mm"
            :placeholder="t('现在')"
          />
        </el-form-item>
      </el-form>

      <div class="sim__result" aria-live="polite">
        <el-alert v-if="failure" type="error" show-icon :closable="false" :title="failure" />

        <div v-if="!result && !failure" class="sim__placeholder surface-card">
          <strong>{{
            panel.rules.value.length ? t('填好请求，点「运行」') : t('还没有规则')
          }}</strong>
          <p>{{ t('结果会列出每条规则是否命中、原因，以及合并后实际发出去的文本。') }}</p>
        </div>

        <template v-if="result">
          <el-alert
            v-if="!result.hostMerge"
            type="warning"
            show-icon
            :closable="false"
            :title="t('宿主没有预览服务，只有规则判定，没有合并结果。')"
          />
          <el-alert
            v-if="result.note"
            type="info"
            show-icon
            :closable="false"
            :title="result.note"
          />

          <section class="surface-card sim__card">
            <h4>{{ t('规则判定') }}</h4>
            <ul v-if="rows.length" class="sim__rows">
              <li v-for="row in rows" :key="row.id" class="verdict" :class="`is-${row.state}`">
                <i v-if="row.tone >= 0" class="verdict__swatch" :class="`tone-${row.tone}`" />
                <el-icon class="verdict__icon">
                  <CircleCheck v-if="row.state === 'applied' || row.state === 'matched'" />
                  <WarningFilled v-else-if="row.state === 'skipped'" />
                  <CircleClose v-else />
                </el-icon>
                <strong class="verdict__name" :title="row.name">{{ row.name }}</strong>
                <span class="verdict__text">{{ row.text }}</span>
              </li>
            </ul>
            <p v-else class="sim__muted">{{ t('没有规则') }}</p>
            <p v-if="result.hostMerge" class="sim__totals">
              {{
                t('合计注入 {p0} · {p1}', {
                  p0: formatBytes(result.injectedBytes),
                  p1: formatTokens(result.injectedTokens),
                })
              }}
            </p>
          </section>

          <section v-if="result.hostMerge" class="surface-card sim__card">
            <SegmentedPrompt
              :title="t('合并后的系统提示词')"
              :segments="result.system"
              :rule-ids="ruleIds"
            />
            <SegmentedPrompt
              :title="t('合并后的用户消息')"
              :segments="result.user"
              :rule-ids="ruleIds"
            />
          </section>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .sim {
    container: pi-sim / inline-size;
    min-width: 0;

    &__layout {
      display: grid;
      grid-template-columns: minmax(0, 1fr);
      gap: 16px;
      align-items: start;
    }

    &__form {
      padding: 16px 18px 6px;

      :deep(.el-form-item) {
        margin-bottom: 14px;
      }

      :deep(.el-select),
      :deep(.el-date-editor.el-input) {
        width: 100%;
      }
    }

    &__pills {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }

    &__pill {
      height: 30px;
      padding: 0 14px;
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

    &__agent {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 16px;

      small {
        color: var(--kp-text-muted);
      }
    }

    &__switches {
      display: flex;
      flex-wrap: wrap;
      gap: 8px 24px;
      margin-bottom: 14px;
    }

    &__switch {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      font-size: 13.5px;
      color: var(--kp-text);
      cursor: pointer;
    }

    &__result {
      display: flex;
      flex-direction: column;
      gap: 12px;
      min-width: 0;
    }

    &__placeholder {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 6px;
      padding: 40px 20px;
      text-align: center;

      strong {
        font-size: 15px;
        color: var(--kp-text);
      }

      p {
        max-width: 360px;
        margin: 0;
        font-size: 13px;
        line-height: 1.6;
        color: var(--kp-text-muted);
      }
    }

    &__card {
      display: flex;
      flex-direction: column;
      gap: 14px;
      padding: 14px 18px;

      h4 {
        margin: 0;
        font-size: 13px;
        font-weight: 600;
        color: var(--kp-text-secondary);
      }
    }

    &__rows {
      display: flex;
      flex-direction: column;
      margin: -4px 0 0;
      padding: 0;
      list-style: none;
    }

    &__muted {
      margin: 0;
      font-size: 12.5px;
      color: var(--kp-text-muted);
    }

    &__totals {
      margin: 0;
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }
  }

  @container pi-sim (min-width: 860px) {
    .sim__layout {
      grid-template-columns: minmax(300px, 380px) minmax(0, 1fr);
    }

    .sim__form {
      position: sticky;
      top: 16px;
    }
  }

  .verdict {
    display: grid;
    grid-template-columns: auto auto minmax(0, 1fr);
    align-items: center;
    column-gap: 8px;
    padding: 8px 0;
    font-size: 13px;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__swatch {
      width: 4px;
      height: 18px;
      border-radius: 2px;
      background: var(--tone);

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
    }

    &__icon {
      font-size: 16px;
      color: var(--kp-text-muted);
    }

    &__name {
      grid-column: 3;
      overflow: hidden;
      font-weight: 600;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__text {
      grid-column: 3;
      font-size: 12.5px;
      color: var(--kp-text-muted);
      overflow-wrap: anywhere;
    }

    &.is-applied .verdict__icon,
    &.is-matched .verdict__icon {
      color: var(--kp-success);
    }

    &.is-skipped .verdict__icon,
    &.is-skipped .verdict__text {
      color: var(--kp-warning);
    }

    &.is-missed .verdict__name {
      font-weight: 500;
      color: var(--kp-text-secondary);
    }
  }
</style>
