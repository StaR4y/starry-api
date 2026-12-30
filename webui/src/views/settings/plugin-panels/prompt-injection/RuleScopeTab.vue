<script setup lang="ts">
  /**
   * 规则编辑器「适用范围」页：对哪些请求生效。协议、模型、API Key、客户端、路径是「属于这些才生效」的名单，
   * 留空表示不限；模型和 Key 另有排除名单。流式、工具、客户端自带 system 三项是请求本身的特征。
   * 通配只有 *，大小写不敏感。
   */
  import { computed, ref } from 'vue';
  import { t } from '@/i18n';
  import type { InjectionProtocol } from '@/api/promptInjection';
  import {
    AGENT_PRESETS,
    PATH_SUGGESTIONS,
    PROTOCOLS,
    countGlobMatches,
    modelGroups,
    protocolLabel,
  } from './promptInjectionMeta';
  import { useRuleEditor } from './ruleEditorContext';

  const { form, errors, models, keys, keyLabel } = useRuleEditor();

  const match = computed(() => form.value.match);

  function toggleProtocol(protocol: InjectionProtocol) {
    const list = match.value.protocols;
    match.value.protocols = list.includes(protocol)
      ? list.filter((item) => item !== protocol)
      : [...list, protocol];
  }

  /* ---------- 模型 ---------- */

  const groups = computed(() => modelGroups(models.value));
  const catalogIds = computed(() => models.value.map((model) => model.id));
  const modelHits = computed(() =>
    match.value.models.length ? countGlobMatches(match.value.models, catalogIds.value) : null,
  );
  const excludeModelHits = computed(() =>
    match.value.excludeModels.length
      ? countGlobMatches(match.value.excludeModels, catalogIds.value)
      : null,
  );
  const excludeModelsOpen = ref(match.value.excludeModels.length > 0);

  /* ---------- API Key ---------- */

  const keyOptions = computed(() =>
    keys.value.map((key) => ({
      value: key.keyId,
      label: keyLabel(key.keyId),
      disabled: false,
      off: !key.enabled,
    })),
  );
  const excludeKeysOpen = ref(match.value.excludeKeys.length > 0);

  /* ---------- 客户端 ---------- */

  function hasAgent(pattern: string) {
    return match.value.agents.some((item) => item.toLowerCase() === pattern.toLowerCase());
  }

  function toggleAgent(pattern: string) {
    match.value.agents = hasAgent(pattern)
      ? match.value.agents.filter((item) => item.toLowerCase() !== pattern.toLowerCase())
      : [...match.value.agents, pattern];
  }

  const streamingOptions = computed(() => [
    { label: t('不限'), value: 'any' },
    { label: t('仅流式'), value: 'only' },
    { label: t('仅非流式'), value: 'never' },
  ]);
  const toolsOptions = computed(() => [
    { label: t('不限'), value: 'any' },
    { label: t('带工具'), value: 'with' },
    { label: t('不带工具'), value: 'without' },
  ]);
  const systemOptions = computed(() => [
    { label: t('不限'), value: 'any' },
    { label: t('没有'), value: 'absent' },
    { label: t('已有'), value: 'present' },
  ]);
</script>

<template>
  <div class="scope-tab">
    <el-form-item :label="t('协议')" :error="errors['match.protocols']">
      <div class="pills" role="group" :aria-label="t('协议')">
        <button
          v-for="protocol in PROTOCOLS"
          :key="protocol"
          type="button"
          class="pill"
          :class="{ 'is-on': match.protocols.includes(protocol) }"
          :aria-pressed="match.protocols.includes(protocol)"
          @click="toggleProtocol(protocol)"
        >
          {{ protocolLabel(protocol) }}
        </button>
        <span v-if="!match.protocols.length" class="scope-tab__hint">{{
          t('不选 = 全部协议')
        }}</span>
      </div>
    </el-form-item>

    <el-form-item :label="t('模型')" :error="errors['match.models']">
      <el-select
        v-model="match.models"
        multiple
        filterable
        allow-create
        default-first-option
        collapse-tags
        collapse-tags-tooltip
        :max-collapsed-tags="4"
        :placeholder="t('留空 = 全部模型；可输入 gpt-* 这样的通配')"
      >
        <el-option-group v-for="group in groups" :key="group.provider" :label="group.provider">
          <el-option
            v-for="model in group.options"
            :key="model.id"
            :value="model.id"
            :label="model.id"
          >
            <span class="model-option">
              <span>{{ model.id }}</span>
              <small v-if="model.name && model.name !== model.id">{{ model.name }}</small>
            </span>
          </el-option>
        </el-option-group>
      </el-select>
      <p class="scope-tab__hint">
        <template v-if="modelHits !== null">
          {{ t('在模型管理里命中 {p0} 个模型。', { p0: modelHits }) }}
        </template>
        {{
          t(
            '客户端写的模型名可能带号池后缀（如 claude-sonnet-4.5@l2），精确名字不会命中它，用通配 claude-sonnet-4.5*。',
          )
        }}
      </p>
      <button
        v-if="!excludeModelsOpen"
        type="button"
        class="link"
        @click="excludeModelsOpen = true"
      >
        {{ t('排除一些模型') }}
      </button>
    </el-form-item>

    <el-form-item
      v-if="excludeModelsOpen"
      :label="t('排除的模型')"
      :error="errors['match.excludeModels']"
    >
      <el-select
        v-model="match.excludeModels"
        multiple
        filterable
        allow-create
        default-first-option
        collapse-tags
        collapse-tags-tooltip
        :max-collapsed-tags="4"
        :placeholder="t('这些模型不注入')"
      >
        <el-option-group v-for="group in groups" :key="group.provider" :label="group.provider">
          <el-option
            v-for="model in group.options"
            :key="model.id"
            :value="model.id"
            :label="model.id"
          />
        </el-option-group>
      </el-select>
      <p v-if="excludeModelHits !== null" class="scope-tab__hint">
        {{ t('在模型管理里命中 {p0} 个模型。', { p0: excludeModelHits }) }}
      </p>
    </el-form-item>

    <el-form-item :label="t('API Key')" :error="errors['match.keys']">
      <el-select
        v-model="match.keys"
        multiple
        filterable
        collapse-tags
        collapse-tags-tooltip
        :max-collapsed-tags="3"
        :placeholder="t('留空 = 全部 Key')"
      >
        <el-option
          v-for="option in keyOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        >
          <span class="model-option">
            <span>{{ option.label }}</span>
            <small v-if="option.off">{{ t('已停用') }}</small>
          </span>
        </el-option>
      </el-select>
      <button v-if="!excludeKeysOpen" type="button" class="link" @click="excludeKeysOpen = true">
        {{ t('排除一些 Key') }}
      </button>
    </el-form-item>

    <el-form-item
      v-if="excludeKeysOpen"
      :label="t('排除的 API Key')"
      :error="errors['match.excludeKeys']"
    >
      <el-select
        v-model="match.excludeKeys"
        multiple
        filterable
        collapse-tags
        collapse-tags-tooltip
        :max-collapsed-tags="3"
        :placeholder="t('这些 Key 不注入')"
      >
        <el-option
          v-for="option in keyOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
    </el-form-item>

    <el-form-item :label="t('客户端（User-Agent）')" :error="errors['match.agents']">
      <div class="pills" role="group" :aria-label="t('常见客户端')">
        <button
          v-for="preset in AGENT_PRESETS"
          :key="preset.pattern"
          type="button"
          class="pill"
          :class="{ 'is-on': hasAgent(preset.pattern) }"
          :aria-pressed="hasAgent(preset.pattern)"
          :title="preset.pattern"
          @click="toggleAgent(preset.pattern)"
        >
          {{ preset.label }}
        </button>
      </div>
      <el-select
        v-model="match.agents"
        class="scope-tab__stack"
        multiple
        filterable
        allow-create
        default-first-option
        :reserve-keyword="false"
        :placeholder="t('留空 = 全部客户端；可输入 claude-cli* 这样的通配')"
      />
    </el-form-item>

    <el-form-item :label="t('请求路径')" :error="errors['match.paths']">
      <el-select
        v-model="match.paths"
        multiple
        filterable
        allow-create
        default-first-option
        :reserve-keyword="false"
        :placeholder="t('留空 = 全部路径；可输入 /v1/messages')"
      >
        <el-option v-for="path in PATH_SUGGESTIONS" :key="path" :value="path" :label="path" />
      </el-select>
    </el-form-item>

    <div class="traits">
      <el-form-item :label="t('流式')">
        <el-segmented v-model="match.streaming" :options="streamingOptions" />
      </el-form-item>
      <el-form-item :label="t('工具')">
        <el-segmented v-model="match.tools" :options="toolsOptions" />
      </el-form-item>
      <el-form-item :label="t('客户端自带 system')">
        <el-segmented v-model="match.system" :options="systemOptions" />
      </el-form-item>
    </div>
  </div>
</template>

<style scoped lang="scss">
  .scope-tab {
    display: flex;
    flex-direction: column;
    gap: 4px;

    :deep(.el-form-item) {
      margin-bottom: 14px;
    }

    :deep(.el-select) {
      width: 100%;
    }

    :deep(.el-form-item__content) {
      flex-direction: column;
      align-items: stretch;
      gap: 6px;
    }

    &__hint {
      margin: 0;
      font-size: 12px;
      line-height: 1.55;
      color: var(--kp-text-muted);
    }

    &__stack {
      margin-top: 2px;
    }
  }

  .pills {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
  }

  .pill {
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

  .link {
    align-self: flex-start;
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

  .model-option {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 16px;

    small {
      color: var(--kp-text-muted);
    }
  }

  .traits {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
    column-gap: 16px;
  }
</style>
