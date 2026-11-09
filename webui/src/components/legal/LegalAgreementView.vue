<script setup lang="ts">
  /**
   * 协议正文（docs/legal 里的《部署与运营协议》或《插件许可与使用协议》），按控制台当前的语言从服务端读取。
   * 正文放在一个可滚动的框里，读到最后才算读完（父组件据此放开「同意」）；读到的是哪一版文本（版本、语言、SHA-256）
   * 交给父组件，同意时原样回传，服务端只接受这一版。
   *
   * 显示时去掉首行的版本标记，把指向其他协议的相对链接换成仓库里的文档地址；记录的摘要是原文的，不受影响。
   * Markdown 渲染器按需加载，不进控制台的首屏包。
   */
  import { nextTick, onMounted, ref, watch } from 'vue';
  import { authApi } from '@/api';
  import { locale, t } from '@/i18n';
  import { docsLink } from '@/utils/docs';
  import type { LegalAgreement, LegalAgreementKind, LegalAgreementRef } from '@/types/api';

  const props = defineProps<{ kind: LegalAgreementKind }>();
  const emit = defineEmits<{
    /** 读到的那一版；读取失败或重新读取时为 null */
    loaded: [agreement: LegalAgreementRef | null];
    /** 是否已经读到最后 */
    read: [read: boolean];
  }>();

  const state = ref<'loading' | 'ready' | 'error'>('loading');
  const html = ref('');
  const box = ref<HTMLElement | null>(null);
  let request = 0;

  /** 显示用的正文：去掉版本标记，相对链接改成仓库文档 */
  function displayed(agreement: LegalAgreement): string {
    return agreement.markdown
      .replace(/^<!--[^\n]*-->\r?\n/, '')
      .replace(
        /\]\(([A-Z_]+(?:\.en)?\.md)\)/g,
        (_, file: string) => `](${docsLink(`legal/${file}`)})`,
      );
  }

  async function load() {
    const id = ++request;
    state.value = 'loading';
    emit('loaded', null);
    emit('read', false);
    try {
      const agreement = await authApi.legalAgreement(props.kind, locale.value);
      const { renderDocument } = await import('@/utils/documentMarkdown');
      if (id !== request) return;
      html.value = renderDocument(displayed(agreement), [], window.location.origin).html;
      state.value = 'ready';
      emit('loaded', {
        version: agreement.version,
        locale: agreement.locale,
        sha256: agreement.sha256,
      });
      await nextTick();
      checkRead();
    } catch {
      if (id === request) state.value = 'error';
    }
  }

  /** 滚到离底部不到一行，或者正文本来就不用滚，就算读完 */
  function checkRead() {
    const element = box.value;
    if (!element || state.value !== 'ready') return;
    if (element.scrollTop + element.clientHeight >= element.scrollHeight - 24) emit('read', true);
  }

  watch(locale, () => void load());
  onMounted(() => void load());
  defineExpose({ reload: load });
</script>

<template>
  <div class="agreement">
    <div
      ref="box"
      class="agreement__body"
      tabindex="0"
      data-test="agreement-body"
      :aria-busy="state === 'loading'"
      @scroll.passive="checkRead"
    >
      <p v-if="state === 'loading'" class="agreement__state">{{ t('正在加载协议…') }}</p>
      <p v-else-if="state === 'error'" class="agreement__state is-error">
        {{ t('协议加载失败。') }}
        <button type="button" class="agreement__retry" @click="load">{{ t('重试') }}</button>
      </p>
      <!-- eslint-disable-next-line vue/no-v-html -- 由 documentMarkdown 渲染并经 DOMPurify 清理 -->
      <div v-else class="agreement__text" v-html="html" />
    </div>
  </div>
</template>

<style scoped lang="scss">
  .agreement__body {
    max-height: min(46vh, 440px);
    overflow-y: auto;
    padding: 4px 18px 8px;
    border: 1px solid var(--el-border-color);
    border-radius: 10px;
    background: var(--kp-surface-strong);
    font-size: 13px;
    line-height: 1.75;
    color: var(--kp-text);

    &:focus-visible {
      outline: 2px solid var(--kp-primary);
      outline-offset: 2px;
    }
  }

  .agreement__state {
    margin: 16px 0;
    color: var(--kp-text-muted);

    &.is-error {
      color: var(--el-color-danger);
    }
  }

  .agreement__retry {
    padding: 0;
    border: 0;
    font: inherit;
    color: var(--kp-primary);
    background: none;
    cursor: pointer;
  }

  .agreement__text {
    overflow-wrap: anywhere;

    :deep(h1) {
      margin: 14px 0 4px;
      font-size: 17px;
    }

    :deep(h2) {
      margin: 18px 0 6px;
      font-size: 14.5px;
    }

    :deep(p),
    :deep(li) {
      margin: 6px 0;
    }

    :deep(ol),
    :deep(ul) {
      padding-left: 1.6em;
    }

    :deep(strong) {
      color: var(--kp-text);
      font-weight: 700;
    }

    :deep(code) {
      font-size: 12px;
    }

    :deep(a) {
      color: var(--kp-primary);
    }
  }
</style>
