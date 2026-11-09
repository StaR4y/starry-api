<script setup lang="ts">
  /**
   * 许可条款与部署协议。只在新部署上出现：首次启动在空数据库里创建 Root 时，服务端记下需要确认，Root 进入控制台后看到这个
   * 对话框；在这之前已经初始化过的部署不会出现。
   *
   * 对话框上方是许可证、源代码地址（运营者设置的 STARRY_SOURCE_URL，随公开外观一起下发；AGPL-3.0 第 13 条）和第三方组件的
   * 许可声明，下面是《部署与运营协议》全文（docs/legal，由服务端提供）。读到协议最后才能勾选，勾选后才能同意；同意时回传
   * 读到的版本、语言和 SHA-256，服务端只接受这一版并记录下来，之后谁都不会再看到。没同意之前对话框关不掉，只能同意或退出登录。
   */
  import { ref } from 'vue';
  import { ElMessage } from 'element-plus';
  import { useRouter } from 'vue-router';
  import { t } from '@/i18n';
  import { useAppearanceStore } from '@/stores/appearance';
  import { useAuthStore } from '@/stores/auth';
  import { ApiError } from '@/utils/http';
  import { LICENSE_NAME, LICENSE_URL, THIRD_PARTY_NOTICES_HREF } from '@/utils/sourceCode';
  import type { LegalAgreementRef } from '@/types/api';
  import LegalAgreementView from './legal/LegalAgreementView.vue';

  const auth = useAuthStore();
  const appearance = useAppearanceStore();
  const router = useRouter();
  const accepting = ref(false);
  const agreement = ref<LegalAgreementRef | null>(null);
  const read = ref(false);
  const agreed = ref(false);
  const viewer = ref<InstanceType<typeof LegalAgreementView> | null>(null);
  const noticesFile = THIRD_PARTY_NOTICES_HREF.replace('./', '');

  function onLoaded(value: LegalAgreementRef | null) {
    agreement.value = value;
    agreed.value = false;
  }

  async function accept() {
    if (!agreement.value || !agreed.value) return;
    accepting.value = true;
    try {
      await auth.acceptLegalConsent(agreement.value);
    } catch (error) {
      if (error instanceof ApiError && error.code === 'LEGAL_AGREEMENT_CHANGED') {
        ElMessage.error(t('协议已经更新，请重新阅读后再同意。'));
        void viewer.value?.reload();
      } else {
        ElMessage.error(
          error instanceof Error && error.message ? error.message : t('确认失败，请重试'),
        );
      }
    } finally {
      accepting.value = false;
    }
  }

  function decline() {
    auth.logout();
    void router.push({ name: 'login' });
  }
</script>

<template>
  <el-dialog
    :model-value="auth.legalConsentRequired"
    :title="t('许可条款与部署协议')"
    width="min(720px, 94vw)"
    :show-close="false"
    :close-on-click-modal="false"
    :close-on-press-escape="false"
    append-to-body
  >
    <div class="legal-consent">
      <p class="legal-consent__intro" data-test="consent-intro">
        {{
          t(
            '使用本软件前，请完整阅读下面的《部署与运营协议》。加粗的条款约定由你承担部署和运营本软件产生的法律责任，请特别留意。',
          )
        }}
      </p>

      <dl class="legal-consent__facts">
        <div>
          <dt>{{ t('软件许可') }}</dt>
          <dd>
            <a
              data-test="license-link"
              :href="LICENSE_URL"
              target="_blank"
              rel="noopener noreferrer"
            >
              {{ LICENSE_NAME }}
            </a>
          </dd>
        </div>
        <div>
          <dt>{{ t('源代码') }}</dt>
          <dd>
            <a
              data-test="source-link"
              :href="appearance.sourceUrl"
              target="_blank"
              rel="noopener noreferrer"
            >
              {{ appearance.sourceUrl }}
            </a>
          </dd>
        </div>
        <div>
          <dt>{{ t('第三方组件') }}</dt>
          <dd>
            <a
              data-test="notices-link"
              :href="THIRD_PARTY_NOTICES_HREF"
              target="_blank"
              rel="noopener noreferrer"
            >
              {{ noticesFile }}
            </a>
          </dd>
        </div>
      </dl>

      <LegalAgreementView ref="viewer" kind="deployment" @loaded="onLoaded" @read="read = $event" />

      <el-checkbox
        v-model="agreed"
        class="legal-consent__check"
        :disabled="!read || !agreement"
        data-test="consent-check"
      >
        {{
          t(
            '我已完整阅读并同意《部署与运营协议》，确认我是本部署的部署者和运营者，并自行承担部署和运营本软件产生的全部法律责任',
          )
        }}
      </el-checkbox>
      <p v-if="agreement && !read" class="legal-consent__hint">
        {{ t('请把协议读到最后，再勾选同意。') }}
      </p>
    </div>
    <template #footer>
      <el-button data-test="consent-decline" @click="decline">{{ t('不同意并退出') }}</el-button>
      <el-button
        type="primary"
        data-test="consent-accept"
        :loading="accepting"
        :disabled="!agreed || !agreement"
        @click="accept"
      >
        {{ t('同意并继续') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .legal-consent {
    display: flex;
    flex-direction: column;
    gap: 14px;
    line-height: 1.6;
  }

  .legal-consent__intro {
    margin: 0;
  }

  .legal-consent__facts {
    display: grid;
    gap: 4px;
    margin: 0;
    font-size: 13px;

    div {
      display: grid;
      grid-template-columns: 6em minmax(0, 1fr);
      gap: 8px;
    }

    dt {
      color: var(--kp-text-muted);
    }

    dd {
      margin: 0;
      overflow-wrap: anywhere;
    }

    a {
      color: var(--kp-primary);
    }
  }

  .legal-consent__check {
    align-items: flex-start;
    height: auto;
    white-space: normal;

    :deep(.el-checkbox__label) {
      line-height: 1.6;
      white-space: normal;
    }
  }

  .legal-consent__hint {
    margin: -8px 0 0 24px;
    font-size: 12px;
    color: var(--kp-text-muted);
  }
</style>
