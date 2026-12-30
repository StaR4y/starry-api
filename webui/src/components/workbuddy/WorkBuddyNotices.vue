<script setup lang="ts">
  /**
   * 账号管理页顶部的 WorkBuddy 提示条，只在有话要说时才出现：
   * - 号池因为上游限制账号而暂停派发（全部 WorkBuddy 请求都停了，只有这里能看到原因）；
   * - 插件在运行但没向宿主注册 / 宿主版本不支持；
   * - 插件里有凭证、宿主里却没有对应账号（不会出现在下面的表格里，在这里重新登记或移除凭证）；
   * - 有登录在等授权、但弹窗已经关了（继续或取消它）；
   * - 暂时连不上插件（多半正在重载，表格里的内容都还在）。
   */
  import { computed, ref } from 'vue';
  import { ElMessageBox } from 'element-plus';
  import { t } from '@/i18n';
  import {
    accountsNotice,
    loginCountdown,
    pluginHealth,
    poolHoldHint,
    poolHoldTitle,
    siteLabel,
  } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  const emit = defineEmits<{
    /** 点了某次登录的「继续」：页面把「新建账号」弹窗打开到 WorkBuddy 登录 */
    (e: 'resume'): void;
  }>();

  const panel = useWorkBuddyPanel();
  const health = computed(() =>
    panel.state.value ? pluginHealth(panel.state.value.plugin) : null,
  );
  const unregistered = computed(() =>
    panel.rows.value.filter((row) => row.status === 'unregistered'),
  );
  /** 在等授权、而且没有被打开着的「新建账号」弹窗显示的登录（弹窗开着时它正在显示的那次不在这里重复提示） */
  const waiting = computed(() => panel.detached.value);
  const unregisteredVisible = ref(false);

  function resume(loginId: string) {
    panel.openAdd({ loginId });
    emit('resume');
  }

  function accountOf(accountId: string) {
    return panel.accounts.value.find((account) => account.accountId === accountId);
  }

  async function register(accountId: string) {
    const account = accountOf(accountId);
    if (account) await panel.registerAccount(account);
  }

  async function remove(accountId: string) {
    const account = accountOf(accountId);
    if (!account) return;
    // 凭证只保存在插件里，移除就没了：和账号表里的「删除」一样先问一句
    const confirmed = await ElMessageBox.confirm(
      t('确认移除 {p0} 的凭证？凭证只保存在插件里，移除后无法恢复，要再用这个账号只能重新登录或导入。', {
        p0: account.nickname || account.accountId,
      }),
      t('危险操作'),
      { type: 'error', confirmButtonText: t('移除凭证'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (confirmed) await panel.removeAccount(account);
  }

  /** 账号太多、状态里只列了一部分时的说明；列全了是空串 */
  const truncated = computed(() => (panel.state.value ? accountsNotice(panel.state.value) : ''));
</script>

<template>
  <div v-if="panel.phase.value === 'ready'" class="wb-notices">
    <el-alert
      v-if="health?.hold"
      type="warning"
      show-icon
      :closable="false"
      :title="poolHoldTitle(health.hold)"
      :description="poolHoldHint()"
    />
    <el-alert
      v-if="health && health.tone !== 'on'"
      type="warning"
      show-icon
      :closable="false"
      :title="t('WorkBuddy 插件：{p0}', { p0: health.headline })"
      :description="health.detail"
    />
    <el-alert
      v-if="panel.offline.value"
      type="warning"
      show-icon
      :closable="false"
      :title="t('暂时连不上 WorkBuddy 插件（可能正在重载）。表格里的内容都还在。')"
    >
      <el-button size="small" @click="panel.load()">{{ t('重试') }}</el-button>
    </el-alert>
    <el-alert
      v-if="truncated"
      type="info"
      show-icon
      :closable="false"
      :title="t('WorkBuddy 插件里的账号太多：{p0}', { p0: truncated })"
      :description="t('排在后面的账号在表格里看不到令牌状态和积分，其它操作不受影响。')"
    />
    <el-alert
      v-if="unregistered.length > 0"
      type="warning"
      show-icon
      :closable="false"
      :title="t('WorkBuddy 插件里有 {p0} 个账号没有登记到宿主，它们不会出现在下面的表格里', { p0: unregistered.length })"
    >
      <el-button size="small" @click="unregisteredVisible = true">{{ t('处理') }}</el-button>
    </el-alert>
    <el-alert
      v-for="login in waiting"
      :key="login.loginId"
      type="info"
      show-icon
      :closable="false"
      :title="
        t('WorkBuddy 登录（{p0}）在等授权，剩余 {p1}', {
          p0: siteLabel(login.site),
          p1: loginCountdown(login, panel.now.value).text,
        })
      "
    >
      <el-button size="small" type="primary" @click="resume(login.loginId)">
        {{ t('继续') }}
      </el-button>
      <el-button size="small" :loading="panel.isBusy(`login:${login.loginId}:cancel`)" @click="panel.cancelLogin(login.loginId)">
        {{ t('取消登录') }}
      </el-button>
    </el-alert>

    <el-dialog
      v-model="unregisteredVisible"
      append-to-body
      :title="t('没有登记到宿主的 WorkBuddy 账号')"
      width="min(560px, 94vw)"
    >
      <p class="wb-notices__hint">
        {{
          t('这些账号的凭证还在 WorkBuddy 插件里，宿主里没有对应的账号。重新登记会在宿主里补建账号；不需要了就移除凭证。')
        }}
      </p>
      <ul class="wb-notices__list">
        <li v-for="row in unregistered" :key="row.key">
          <div>
            <strong :title="row.title">{{ row.title }}</strong>
            <small>{{ row.siteText }}</small>
          </div>
          <div class="wb-notices__actions">
            <el-button
              size="small"
              type="primary"
              :loading="panel.isBusy(`account:${row.accountId}:register`)"
              @click="register(row.accountId)"
            >
              {{ t('重新登记') }}
            </el-button>
            <el-button
              size="small"
              type="danger"
              plain
              :loading="panel.isBusy(`account:${row.accountId}:remove`)"
              @click="remove(row.accountId)"
            >
              {{ t('移除凭证') }}
            </el-button>
          </div>
        </li>
      </ul>
      <el-empty v-if="unregistered.length === 0" :image-size="64" :description="t('都处理好了')" />
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
  .wb-notices {
    display: flex;
    flex-direction: column;
    gap: 8px;
    margin-bottom: 12px;

    &:empty {
      display: none;
    }

    &__hint {
      margin: 0 0 12px;
      color: var(--kp-text-secondary);
      font-size: 13px;
      line-height: 1.6;
    }

    &__list {
      display: flex;
      flex-direction: column;
      margin: 0;
      padding: 0;
      list-style: none;
      border: 1px solid var(--el-border-color);
      border-radius: 8px;

      li {
        display: flex;
        flex-wrap: wrap;
        align-items: center;
        justify-content: space-between;
        gap: 8px;
        padding: 10px 14px;

        & + li {
          border-top: 1px solid var(--kp-divider);
        }
      }

      strong {
        margin-right: 10px;
        font-size: 13.5px;
      }

      small {
        color: var(--kp-text-muted);
      }
    }

    &__actions {
      display: flex;
      gap: 8px;
    }
  }
</style>
