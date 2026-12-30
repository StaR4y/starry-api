<script setup lang="ts">
  /**
   * 浏览器登录：选站点 → 开始登录 → 给出授权链接（复制 / 在新标签页打开）、倒计时和实时状态，
   * 用户在浏览器里登录后插件在后台拿到令牌；「我已完成登录」让插件立刻再查一次。
   * 面板在登录进行中每 3 秒读一次状态，登录完成时对话框自己关上。授权链接只当文字和 http(s) 链接用，从不当 HTML。
   */
  import { computed } from 'vue';
  import { ElMessage } from 'element-plus';
  import { CopyDocument, Loading, TopRight } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { copyText } from '@/utils/clipboard';
  import { SITES, authLink, loginCountdown, loginEndedTitle, siteLabel } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  const panel = useWorkBuddyPanel();
  const login = computed(() => panel.trackedLogin.value);
  const pending = computed(() => login.value?.status === 'pending');
  const ended = computed(() =>
    login.value && login.value.status !== 'pending' ? login.value : null,
  );
  const link = computed(() => authLink(login.value?.authUrl));
  const countdown = computed(() =>
    login.value ? loginCountdown(login.value, panel.now.value) : null,
  );
  const starting = computed(() => panel.isBusy('login:start'));
  const checking = computed(
    () => !!login.value && panel.isBusy(`login:${login.value.loginId}:check`),
  );
  const cancelling = computed(
    () => !!login.value && panel.isBusy(`login:${login.value.loginId}:cancel`),
  );

  async function copy() {
    const url = login.value?.authUrl;
    if (!url) return;
    try {
      await copyText(url);
      ElMessage.success(t('已复制'));
    } catch {
      ElMessage.warning(t('复制失败，请手动选中链接'));
    }
  }
</script>

<template>
  <div class="login">
    <template v-if="!pending">
      <el-alert
        v-if="ended"
        class="login__alert"
        :type="ended.status === 'cancelled' ? 'info' : 'warning'"
        show-icon
        :closable="false"
        :title="loginEndedTitle(ended.status)"
        :description="ended.message || undefined"
      />

      <fieldset class="login__sites">
        <legend>{{ t('站点') }}</legend>
        <el-radio-group v-model="panel.dialog.site" :disabled="starting" :aria-label="t('站点')">
          <el-radio v-for="site in SITES" :key="site" :value="site" border>
            {{ siteLabel(site) }}
          </el-radio>
        </el-radio-group>
      </fieldset>

      <div class="login__actions">
        <el-button type="primary" :loading="starting" @click="panel.startLogin(panel.dialog.site)">
          {{ t('开始登录') }}
        </el-button>
      </div>
    </template>

    <template v-else-if="login">
      <p class="login__step">
        {{ t('在浏览器里打开下面的授权链接，登录并授权。') }}
        <strong>{{ siteLabel(login.site) }}</strong>
      </p>

      <div class="login__link">
        <a v-if="link" class="login__url" :href="link" target="_blank" rel="noopener noreferrer">
          {{ login.authUrl }}
        </a>
        <span v-else class="login__url is-plain">{{ login.authUrl || '—' }}</span>
        <div class="login__buttons">
          <el-button :icon="CopyDocument" :disabled="!login.authUrl" @click="copy">
            {{ t('复制链接') }}
          </el-button>
          <el-button
            v-if="link"
            type="primary"
            tag="a"
            :icon="TopRight"
            :href="link"
            target="_blank"
            rel="noopener noreferrer"
          >
            {{ t('在新标签页打开') }}
          </el-button>
        </div>
      </div>
      <el-alert
        v-if="!link"
        type="warning"
        show-icon
        :closable="false"
        :title="t('授权链接无法识别，请取消后重新开始。')"
      />

      <p class="login__state" role="status" aria-live="polite">
        <el-icon class="is-loading" aria-hidden="true"><Loading /></el-icon>
        <span>{{ t('等待授权…') }}</span>
        <span v-if="countdown" class="login__time">
          {{ countdown.over ? t('已超时，等待插件确认') : t('剩余 {p0}', { p0: countdown.text }) }}
        </span>
      </p>

      <div class="login__actions">
        <el-button
          :loading="cancelling"
          :disabled="checking"
          @click="panel.cancelLogin(login.loginId)"
        >
          {{ t('取消登录') }}
        </el-button>
        <el-button
          type="primary"
          :loading="checking"
          :disabled="cancelling"
          @click="panel.checkLogin(login.loginId)"
        >
          {{ t('我已完成登录') }}
        </el-button>
      </div>
    </template>
  </div>
</template>

<style scoped lang="scss">
  .login {
    display: flex;
    flex-direction: column;
    gap: 14px;
    min-width: 0;

    &__sites {
      min-width: 0;
      margin: 0;
      padding: 0;
      border: 0;

      legend {
        margin-bottom: 8px;
        padding: 0;
        font-size: 13px;
        color: var(--kp-text-secondary);
      }

      :deep(.el-radio-group) {
        display: flex;
        flex-direction: column;
        align-items: stretch;
        gap: 8px;
      }

      :deep(.el-radio) {
        width: 100%;
        height: 40px;
        margin: 0;
      }
    }

    &__step {
      margin: 0;
      font-size: 13.5px;
      line-height: 1.6;
      color: var(--kp-text-secondary);

      strong {
        margin-left: 6px;
        font-weight: 600;
        color: var(--kp-text);
      }
    }

    &__link {
      display: flex;
      flex-direction: column;
      gap: 10px;
      padding: 10px 12px;
      border: 1px solid var(--el-border-color);
      border-radius: 8px;
      background: color-mix(in srgb, var(--kp-text-muted) 8%, transparent);
    }

    &__url {
      max-height: 96px;
      overflow: auto;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12.5px;
      line-height: 1.55;
      color: var(--kp-primary);
      word-break: break-all;

      &.is-plain {
        color: var(--kp-text);
      }
    }

    &__buttons {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;

      :deep(.el-button + .el-button) {
        margin-left: 0;
      }

      :deep(a.el-button) {
        text-decoration: none;
      }
    }

    &__state {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 4px 10px;
      margin: 0;
      font-size: 13.5px;
      color: var(--kp-text);

      .el-icon {
        color: var(--kp-primary);
      }
    }

    &__time {
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-secondary);
    }

    &__actions {
      display: flex;
      flex-wrap: wrap;
      justify-content: flex-end;
      gap: 8px;

      :deep(.el-button + .el-button) {
        margin-left: 0;
      }
    }
  }
</style>
