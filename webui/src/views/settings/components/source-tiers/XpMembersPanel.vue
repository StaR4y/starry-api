<script setup lang="ts">
  /**
   * 跨协议成员（中转）：登记在这个厂商号池里的 OpenAI 兼容 Key，替这个厂商的模型服务。每一行是一个中转：它在哪个号池、
   * 映射了几个模型（几个已验证）、此刻为什么能或不能服务（层），和最近的指标；还有本节点为什么没有给请求用中转。
   *
   * 中转的增改和移除各自单独保存（POST …/members，带读取时的配置版本），不经页面的「保存」，所以页面上有未保存的修改时
   * 不能改它们：保存的结果是整个厂商的最新配置，会替换掉草稿。
   */
  import { computed, ref } from 'vue';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import { Delete, Edit, Plus } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { ApiError } from '@/utils/http';
  import { formatDateTime, formatNumber, shorten } from '@/utils/format';
  import {
    SOURCE_TIER_VERSION_CONFLICT,
    sourceTiersApi,
    type SourceTierMember,
    type SourceTierVendor,
    type SourceTierXpFigures,
    type SourceTierXpRelay,
    type SourceTierXpStatus,
  } from '@/api/sourceTiers';
  import type { Account } from '@/types/api';
  import ProviderBadge from '@/views/accounts/components/ProviderBadge.vue';
  import MetricStrip, { type StripMetric } from './MetricStrip.vue';
  import TierSectionHead from './TierSectionHead.vue';
  import { formatPercent, layerHint, layerLabel } from './tierStatusMeta';
  import {
    estimatedPercent,
    figureTone,
    formatLatency,
    relayErrorMessage,
    skipReasonHint,
    skipReasonLabel,
    successPercent,
    unbilledPercent,
    withheldPercent,
    withheldTokens,
  } from './xpMeta';

  const props = defineProps<{
    /** 已保存的厂商配置 */
    vendor: SourceTierVendor;
    accounts: Account[];
    /** 这个厂商的中转状态；还没有读到、或没有中转时为 null */
    xp: SourceTierXpStatus | null;
    windowMinutes: number;
    /** 不能增改移除中转的原因（页面有未保存的修改）；可以时为空 */
    blocked: string;
    /** 这个版本是否接受跨协议成员行 */
    supported: boolean;
  }>();
  const emit = defineEmits<{
    add: [];
    edit: [accountId: string];
    /** 一个中转已移除：上层用返回的配置替换已保存的配置 */
    saved: [vendor: SourceTierVendor];
    /** 移除被 409 版本冲突拒绝：上层重新读取最新配置 */
    conflict: [];
  }>();

  const removing = ref('');

  const relays = computed<SourceTierMember[]>(() =>
    props.vendor.members.filter((member) => member.protocol),
  );
  const accountById = computed(() => new Map(props.accounts.map((a) => [a.accountId, a])));
  const tierOf = computed(() => new Map(props.vendor.tiers.map((tier) => [tier.tierId, tier])));
  const hasTiers = computed(() => props.vendor.tiers.length > 0);

  function statusOf(accountId: string): SourceTierXpRelay | null {
    return props.xp?.relays.find((relay) => relay.accountId === accountId) ?? null;
  }

  function accountName(accountId: string) {
    return accountById.value.get(accountId)?.email || accountId;
  }

  /** 「扣下」的提示：谁承担，以及中转为这些被扣下的应答报告的令牌（有的话） */
  function withheldHint(figures: SourceTierXpFigures): string {
    const hint = t(
      '网关把中转的应答扣下（内容过滤，或在网关自己的输出上限处丢了调用）：没人为它付费，由你承担；不是中转的故障',
    );
    const tokens = withheldTokens(figures);
    if (!tokens) return hint;
    return `${hint}。${t('中转为这些应答报告的用量：输入 {p0}、输出 {p1} 个令牌', {
      p0: formatNumber(tokens.input),
      p1: formatNumber(tokens.output),
    })}`;
  }

  function tierLabel(tierId: string) {
    const tier = tierOf.value.get(tierId);
    return tier ? `L${tier.level} · ${tier.name}` : tierId;
  }

  /** 已启用的映射数和其中已验证的（取自保存的配置，状态没读到时也能显示） */
  function mappingCounts(member: SourceTierMember) {
    const enabled = (member.models ?? []).filter((model) => model.enabled !== false);
    return { enabled: enabled.length, verified: enabled.filter((model) => model.verified).length };
  }

  const rows = computed(() =>
    relays.value.map((member) => {
      const status = statusOf(member.accountId);
      const counts = mappingCounts(member);
      return {
        member,
        account: accountById.value.get(member.accountId),
        status,
        counts,
        allVerified: counts.enabled > 0 && counts.verified === counts.enabled,
        figures: status && status.figures.attempts > 0 ? status.figures : null,
      };
    }),
  );

  /** 一个中转最近的指标：尝试、成功率、估算比例、中断数、扣下数、p95 */
  function metricsOf(figures: SourceTierXpFigures): StripMetric[] {
    const success = successPercent(figures);
    const estimated = estimatedPercent(figures);
    return [
      { key: 'attempts', label: t('尝试'), value: formatNumber(figures.attempts) },
      {
        key: 'success',
        label: t('成功'),
        value: formatPercent(success),
        tone: figureTone('success', success),
      },
      {
        key: 'estimated',
        label: t('估算'),
        value: formatPercent(estimated),
        tone: figureTone('estimated', estimated),
        hint: t('用量由网关估算的占已服务尝试的比例；超过 5% 标红'),
      },
      {
        key: 'interrupted',
        label: t('中断'),
        value: formatNumber(figures.interrupted),
        tone: figureTone('unbilled', unbilledPercent(figures)),
        hint: t('中转可能已经生成、没人付费的中断，由你承担'),
      },
      {
        key: 'withheld',
        label: t('扣下'),
        value: formatNumber(figures.withheld),
        tone: figureTone('withheld', withheldPercent(figures)),
        hint: withheldHint(figures),
      },
      { key: 'p95', label: 'p95', value: formatLatency(figures.p95Ms) },
    ];
  }

  const skips = computed(() => props.xp?.skips ?? []);

  async function remove(member: SourceTierMember) {
    if (removing.value || props.blocked) return;
    const confirmed = await ElMessageBox.confirm(
      t(
        '移除中转「{p0}」？它的映射和验证都会删除。账号本身不受影响；如果它没有在别的厂商登记为专用中转，会重新服务 GLM 等兼容模型请求。',
        {
          p0: accountName(member.accountId),
        },
      ),
      t('移除中转'),
      { type: 'warning', confirmButtonText: t('移除'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return;
    removing.value = member.accountId;
    try {
      const saved = await sourceTiersApi.upsertMembers(props.vendor.vendor, {
        expectedVersion: props.vendor.version,
        removeAccountIds: [member.accountId],
      });
      emit('saved', saved);
      ElMessage.success(t('已移除'));
    } catch (err) {
      if (err instanceof ApiError && err.code === SOURCE_TIER_VERSION_CONFLICT) {
        emit('conflict');
        ElMessage.warning(
          t('这个厂商的号池配置刚被其他人修改，已重新读取最新配置，请确认后再试一次。'),
        );
      } else {
        ElMessage.error(err instanceof ApiError ? relayErrorMessage(err) : t('服务暂时不可用'));
      }
    } finally {
      removing.value = '';
    }
  }
</script>

<template>
  <section class="relays">
    <TierSectionHead :title="t('中转')" doc="relays">
      <el-tooltip
        :disabled="!blocked && hasTiers"
        :content="blocked || t('先保存至少一个号池')"
        placement="top"
      >
        <span>
          <el-button
            :icon="Plus"
            type="primary"
            :disabled="!supported || !!blocked || !hasTiers"
            @click="emit('add')"
          >
            {{ t('登记中转') }}
          </el-button>
        </span>
      </el-tooltip>
    </TierSectionHead>

    <el-alert
      v-if="!supported"
      class="relays__alert"
      type="info"
      show-icon
      :closable="false"
      :title="t('当前版本尚不支持跨协议成员。')"
    />
    <el-alert
      v-else-if="blocked"
      class="relays__alert"
      type="warning"
      show-icon
      :closable="false"
      :title="blocked"
    />

    <div v-if="rows.length" class="relays__list" role="list" :aria-label="t('中转')">
      <article
        v-for="row in rows"
        :key="row.member.accountId"
        class="relay surface-card"
        role="listitem"
      >
        <header class="relay__head">
          <div class="relay__who">
            <strong :title="accountName(row.member.accountId)">{{
              accountName(row.member.accountId)
            }}</strong>
            <small :title="row.member.accountId">{{ shorten(row.member.accountId, 12, 6) }}</small>
            <ProviderBadge
              v-if="row.account"
              :provider="row.account.provider"
              :auth-method="row.account.authMethod"
              :color="row.account.badgeColor"
            />
          </div>
          <div class="relay__tags">
            <span class="relay__tier">{{ tierLabel(row.member.tierId) }}</span>
            <el-tag
              v-if="row.member.exclusive === false"
              size="small"
              effect="plain"
              type="warning"
            >
              {{ t('非专用') }}
            </el-tag>
            <el-tooltip v-if="row.status" :content="layerHint(row.status.layer)" placement="top">
              <span class="relay__layer" :class="`is-${row.status.layer}`" tabindex="0">
                <i />{{ layerLabel(row.status.layer) }}
              </span>
            </el-tooltip>
            <span class="relay__mapping" :class="{ 'is-verified': row.allVerified }">
              {{ t('映射 {p0}，已验证 {p1}', { p0: row.counts.enabled, p1: row.counts.verified }) }}
            </span>
          </div>
          <div class="relay__actions">
            <el-button
              :icon="Edit"
              :disabled="!supported || !!blocked"
              @click="emit('edit', row.member.accountId)"
            >
              {{ t('编辑与验证') }}
            </el-button>
            <el-tooltip :content="t('移除中转')" placement="top">
              <el-button
                text
                circle
                type="danger"
                :icon="Delete"
                :loading="removing === row.member.accountId"
                :disabled="!supported || !!blocked || !!removing"
                :aria-label="t('移除中转')"
                @click="remove(row.member)"
              />
            </el-tooltip>
          </div>
        </header>

        <div class="relay__figures">
          <span class="relay__window">{{ t('最近 {p0} 分钟', { p0: windowMinutes }) }}</span>
          <MetricStrip v-if="row.figures" :metrics="metricsOf(row.figures)" />
          <span v-else class="relay__none">{{ t('没有发给它的尝试') }}</span>
        </div>
      </article>
    </div>

    <div v-else class="relays__empty surface-card">
      <p>{{ t('还没有登记中转。') }}</p>
    </div>

    <div v-if="skips.length && xp" class="relays__skips surface-card">
      <p>
        {{
          t('本节点自 {p0} 起跳过中转的原因和次数：', {
            p0: formatDateTime(xp.skipsSince),
          })
        }}
      </p>
      <ul>
        <li v-for="skip in skips" :key="`${skip.tierId}/${skip.reason}`">
          <el-tooltip :content="skipReasonHint(skip.reason)" placement="top">
            <span class="relays__skip" tabindex="0">
              <span>{{ tierOf.get(skip.tierId)?.name ?? skip.tierId }}</span>
              {{ skipReasonLabel(skip.reason) }}
              <strong>{{ formatNumber(skip.count) }}</strong>
            </span>
          </el-tooltip>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .relays {
    min-width: 0;

    &__alert {
      margin-bottom: 10px;
    }

    &__list {
      display: flex;
      flex-direction: column;
      gap: 10px;
      min-width: 0;
    }

    &__empty {
      padding: 26px 16px;
      text-align: center;

      p {
        margin: 0;
        font-size: 13.5px;
        color: var(--kp-text-muted);
      }
    }

    &__skips {
      margin-top: 12px;
      padding: 12px 16px;

      p {
        margin: 0 0 8px;
        font-size: 12px;
        color: var(--kp-text-muted);
      }

      ul {
        display: flex;
        flex-wrap: wrap;
        gap: 6px;
        margin: 0;
        padding: 0;
        list-style: none;
      }
    }

    &__skip {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 2px 8px;
      border: 1px solid var(--el-border-color);
      border-radius: 6px;
      font-size: 12px;
      color: var(--kp-text-secondary);
      cursor: help;

      span {
        color: var(--kp-text-muted);
      }

      strong {
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }
    }
  }

  .relay {
    container: relay / inline-size;
    padding: 14px 18px;

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 16px;
    }

    &__who {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 4px 10px;
      min-width: 0;

      strong {
        overflow: hidden;
        max-width: 280px;
        font-size: 14.5px;
        font-weight: 600;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      small {
        font-family: var(
          --el-font-family-monospace,
          ui-monospace,
          SFMono-Regular,
          Menlo,
          monospace
        );
        font-size: 11.5px;
        color: var(--kp-text-muted);
      }
    }

    &__tags {
      display: flex;
      flex: 1 1 auto;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 10px;
    }

    &__tier {
      padding: 1px 8px;
      border-radius: 6px;
      font-size: 12px;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);
    }

    &__layer {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: var(--kp-text-secondary);
      cursor: help;

      i {
        width: 7px;
        height: 7px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.is-ready i {
        background: var(--kp-success);
      }

      &.is-busy i {
        background: var(--kp-warning);
      }

      &.is-unavailable i {
        background: var(--kp-danger);
      }

      &.is-unopened i {
        background: var(--el-color-primary);
      }
    }

    &__mapping {
      font-size: 12px;
      color: var(--el-color-warning);

      &.is-verified {
        color: var(--kp-text-secondary);
      }
    }

    &__actions {
      display: flex;
      align-items: center;
      gap: 4px;
      margin-left: auto;

      .el-button {
        margin: 0;
      }
    }

    &__figures {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 22px;
      margin-top: 12px;
      padding-top: 12px;
      border-top: 1px solid var(--kp-divider);
    }

    &__window {
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__none {
      font-size: 12.5px;
      color: var(--kp-text-muted);
    }
  }
</style>
