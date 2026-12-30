<script setup lang="ts">
  /**
   * 开启开发者模式：读完并同意《插件许可与使用协议》，再用 Root 的当前密码和发到绑定邮箱的验证码验证。
   * 读到的是哪一版协议（版本、语言、SHA-256）随请求回传，服务端只接受当前这一版，并写进操作审计。
   */
  import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue';
  import { ElMessage } from 'element-plus';
  import { Check, Lock, Message } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { pluginsApi } from '@/api/plugins';
  import LegalAgreementView from '@/components/legal/LegalAgreementView.vue';
  import type { LegalAgreementRef } from '@/types/api';
  import { ApiError } from '@/utils/http';

  const open = defineModel<boolean>({ required: true });
  const props = defineProps<{ rootEmail: string }>();
  const emit = defineEmits<{ enabled: [] }>();

  /** 验证码的有效期（和后端一样）。从收到回答时算起，不看后端给的时刻：两边的钟可能差几分钟 */
  const CODE_VALID_MS = 10 * 60_000;

  const form = reactive({ password: '', code: '', challengeId: '', acceptRisk: false });
  const busy = ref(false);
  const sending = ref(false);
  const failure = ref('');
  const resendAt = ref(0);
  const expiry = ref(0);
  const now = ref(Date.now());
  const countdown = computed(() => Math.max(0, Math.ceil((resendAt.value - now.value) / 1000)));
  let timer: ReturnType<typeof setInterval> | undefined;

  const agreement = ref<LegalAgreementRef | null>(null);
  const agreementRead = ref(false);
  const agreementView = ref<InstanceType<typeof LegalAgreementView> | null>(null);

  function onAgreementLoaded(value: LegalAgreementRef | null) {
    agreement.value = value;
    form.acceptRisk = false;
  }

  /** 密码和验证码不留在页面里；重发的冷却时间要留着 */
  function forget() {
    Object.assign(form, { password: '', code: '', challengeId: '', acceptRisk: false });
    expiry.value = 0;
    failure.value = '';
  }

  function message(error: unknown) {
    return error instanceof Error ? error.message : t('操作失败');
  }

  async function sendCode() {
    if (!form.password || sending.value || countdown.value > 0) return;
    sending.value = true;
    failure.value = '';
    form.challengeId = '';
    form.code = '';
    try {
      const challenge = await pluginsApi.sendCode(form.password);
      form.challengeId = challenge.id;
      now.value = Date.now();
      expiry.value = now.value + CODE_VALID_MS;
      resendAt.value = now.value + challenge.resendAfterSeconds * 1000;
      ElMessage.success(t('验证码已发送至 {p0}', { p0: challenge.email }));
    } catch (error) {
      failure.value = message(error);
    } finally {
      sending.value = false;
    }
  }

  async function enable() {
    if (!form.challengeId || !/^\d{6}$/.test(form.code) || !form.acceptRisk || !agreement.value) return;
    busy.value = true;
    failure.value = '';
    try {
      await pluginsApi.enable({
        ...form,
        agreementVersion: agreement.value.version,
        agreementLocale: agreement.value.locale,
        agreementSha256: agreement.value.sha256,
      });
      open.value = false;
      ElMessage.success(t('开发者模式已开启'));
      emit('enabled');
    } catch (error) {
      failure.value = message(error);
      // 协议在这期间更新了：重新读取，要求重新读完再同意
      if (error instanceof ApiError && error.code === 'PLUGIN_AGREEMENT_CHANGED') {
        void agreementView.value?.reload();
      }
    } finally {
      busy.value = false;
    }
  }

  watch(open, (visible) => {
    clearInterval(timer);
    if (!visible) return;
    forget();
    now.value = Date.now();
    timer = setInterval(() => (now.value = Date.now()), 1000);
  });
  onBeforeUnmount(() => {
    clearInterval(timer);
    forget();
  });
</script>

<template>
  <el-dialog
    v-model="open"
    append-to-body
    :title="t('开启开发者模式')"
    width="min(680px, 94vw)"
    :close-on-click-modal="false"
    :close-on-press-escape="!busy && !sending"
    :show-close="!busy && !sending"
    @closed="forget"
  >
    <section
      class="agreement"
      data-test="plugin-agreement"
      :aria-label="t('插件许可与使用协议')"
    >
      <p>
        {{ t('开启前请完整阅读《插件许可与使用协议》。加粗的条款约定由你承担安装和运行插件的全部法律责任。') }}
      </p>
      <LegalAgreementView
        v-if="open"
        ref="agreementView"
        kind="plugin"
        @loaded="onAgreementLoaded"
        @read="agreementRead = $event"
      />
    </section>
    <el-form label-position="top" class="verify" @submit.prevent="enable">
      <el-form-item :label="t('初始管理员 root 的当前密码')">
        <el-input
          v-model="form.password"
          type="password"
          show-password
          :prefix-icon="Lock"
          autocomplete="current-password"
          maxlength="256"
          :disabled="busy || sending"
        />
      </el-form-item>
      <el-form-item :label="t('root 邮箱：{p0}', { p0: props.rootEmail || t('未绑定') })">
        <div class="verify__code">
          <el-input
            v-model="form.code"
            :prefix-icon="Message"
            :placeholder="t('六位验证码')"
            inputmode="numeric"
            autocomplete="one-time-code"
            maxlength="6"
            :disabled="busy"
          />
          <el-button
            :loading="sending"
            :disabled="!form.password || countdown > 0 || !props.rootEmail || busy"
            @click="sendCode"
          >
            {{ countdown ? `${countdown}s` : t('发送验证码') }}
          </el-button>
        </div>
      </el-form-item>
      <p v-if="!props.rootEmail" class="verify__problem">
        {{ t('没有绑定邮箱，收不到验证码。') }}
        <RouterLink :to="{ name: 'users' }" @click="open = false">
          {{ t('去用户管理绑定') }}
        </RouterLink>
      </p>
      <p v-else-if="expiry && now >= expiry" class="verify__problem">
        {{ t('验证码已过期，请重新发送。') }}
      </p>
      <el-checkbox
        v-model="form.acceptRisk"
        :disabled="busy || !agreement || !agreementRead"
        data-test="plugin-agreement-accept"
      >
        {{ t('我已完整阅读并同意《插件许可与使用协议》，接受安装和运行来自第三方的插件，并自行承担由此产生的全部法律责任') }}
      </el-checkbox>
      <p v-if="agreement && !agreementRead" class="verify__hint">
        {{ t('请把协议读到最后，再勾选同意。') }}
      </p>
      <el-alert v-if="failure" :title="failure" type="error" show-icon :closable="false" />
    </el-form>
    <template #footer>
      <el-button :disabled="busy || sending" @click="open = false">{{ t('取消') }}</el-button>
      <el-button
        type="primary"
        :icon="Check"
        :loading="busy"
        :disabled="
          !form.acceptRisk ||
            !agreement ||
            !form.challengeId ||
            !/^\d{6}$/.test(form.code) ||
            now >= expiry ||
            sending
        "
        @click="enable"
      >
        {{ t('验证并开启') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .agreement {
    display: flex;
    flex-direction: column;
    gap: 10px;

    p {
      margin: 0;
      font-size: 13px;
      line-height: 1.6;
    }
  }

  .verify {
    margin-top: 20px;

    .el-checkbox {
      height: auto;
      margin-bottom: 12px;
      align-items: flex-start;
    }

    :deep(.el-checkbox__label) {
      white-space: normal;
      line-height: 1.5;
    }

    :deep(.el-checkbox__input) {
      margin-top: 3px;
    }

    &__code {
      display: flex;
      gap: 8px;
      width: 100%;

      .el-input {
        min-width: 0;
      }

      .el-button {
        flex: 0 0 116px;
      }
    }

    &__problem {
      margin: -8px 0 12px;
      font-size: 12px;
      color: var(--el-color-danger);

      a {
        color: var(--kp-primary);
      }
    }

    &__hint {
      margin: -6px 0 12px 24px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }
  }
</style>
