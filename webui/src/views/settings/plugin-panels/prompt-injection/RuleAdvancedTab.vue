<script setup lang="ts">
  /**
   * 规则编辑器「高级」页：命中后是否停止往下匹配，以及用一段标记避免重复注入。
   */
  import { t } from '@/i18n';
  import { MAX_MARKER_CHARS } from './promptInjectionMeta';
  import { useRuleEditor } from './ruleEditorContext';

  const { form, errors } = useRuleEditor();

  function clear() {
    delete errors.value.skipIfContains;
  }
</script>

<template>
  <div class="advanced-tab">
    <section class="row">
      <div class="row__text">
        <strong>{{ t('命中后停止') }}</strong>
        <small>
          {{
            t('这条规则命中后，排在它后面的规则不再匹配。适合把具体的规则放前面、通用的放最后。')
          }}
        </small>
      </div>
      <el-switch v-model="form.stopOnMatch" :aria-label="t('命中后停止')" />
    </section>

    <el-form-item :label="t('已含标记时跳过')" :error="errors.skipIfContains">
      <el-input
        v-model="form.skipIfContains"
        :maxlength="MAX_MARKER_CHARS"
        show-word-limit
        :placeholder="t('例如规则文本里的一句特征话')"
        @input="clear"
      />
      <p class="advanced-tab__hint">
        {{
          t(
            '这条规则要加进的那段文本（系统提示词或那条用户消息）里已经有这段文字时，跳过本规则，避免重复注入——比如请求先经过了另一个网关，或客户端自己写过。区分大小写。',
          )
        }}
      </p>
    </el-form-item>
  </div>
</template>

<style scoped lang="scss">
  .advanced-tab {
    display: flex;
    flex-direction: column;
    gap: 18px;

    :deep(.el-form-item) {
      margin-bottom: 0;
    }

    :deep(.el-form-item__content) {
      flex-direction: column;
      align-items: stretch;
      gap: 6px;
    }

    &__hint {
      margin: 0;
      font-size: 12px;
      line-height: 1.6;
      color: var(--kp-text-muted);
    }
  }

  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    padding: 12px 16px;
    border: 1px solid var(--el-border-color);
    border-radius: 8px;
    background: var(--kp-surface);

    &__text {
      display: flex;
      flex-direction: column;
      gap: 2px;
      min-width: 0;

      strong {
        font-size: 14px;
        color: var(--kp-text);
      }

      small {
        font-size: 12px;
        line-height: 1.55;
        color: var(--kp-text-muted);
      }
    }
  }
</style>
