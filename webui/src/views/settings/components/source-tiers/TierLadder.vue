<script setup lang="ts">
  /**
   * 号池阶梯：一个厂商的号池从 L1 往下排成一列卡片，请求在上一级全部不可用时落到下一级。
   * 每张卡片同时给出配置和实时状态（状态每 15 秒由上层读一次，按标识对应已保存的号池）。
   *
   * 这里改的都是草稿：卡片上的开关、编辑对话框、拖动排序、指定账号，都交回新的号池或固定列表，
   * 删除号池和套用预设交给上层（要同时处理中转和固定在号池上的账号）。
   */
  import { computed, reactive, ref } from 'vue';
  import { ElMessage } from 'element-plus';
  import { ArrowDown, MagicStick, Plus, Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { SourceTierVendorStatus, SourceTierWarning } from '@/api/sourceTiers';
  import type { Account } from '@/types/api';
  import { formatDateTime } from '@/utils/format';
  import TierCard, { type TierCardPin } from './TierCard.vue';
  import TierEditDialog from './TierEditDialog.vue';
  import PinAddDialog from './PinAddDialog.vue';
  import TierSectionHead from './TierSectionHead.vue';
  import {
    MAX_TIERS,
    lowestEnabledKey,
    moveItem,
    newTier,
    tierProblems,
    type PinDraft,
    type RelayDraft,
    type TierDraft,
    type TierPreset,
  } from './sourceTiersMeta';
  import { notServingReason } from './tierStatusMeta';

  const props = defineProps<{
    vendor: string;
    tiers: TierDraft[];
    pins: PinDraft[];
    relays: RelayDraft[];
    accounts: Account[];
    /** 不能再被固定的账号：草稿里登记为中转的，以及在别的厂商登记为专用中转的 */
    relayAccountIds: string[];
    /** 已保存配置的警告：MEMBER_NOT_SERVING_VENDOR 和 PIN_ON_EXCLUSIVE_RELAY 标出无效的固定 */
    warnings: SourceTierWarning[];
    /** 每个号池（按行 key）在已保存配置里收下的启用账号数 */
    placed: Record<string, number>;
    status: SourceTierVendorStatus | null;
    statusState: 'loading' | 'ready' | 'error';
    statusError: string;
    statusAt: string | null;
    statusRefreshing: boolean;
    windowMinutes: number;
    nativeTiers: boolean;
    presets: TierPreset[];
    copyEnabled: boolean;
    disabled?: boolean;
  }>();
  const emit = defineEmits<{
    'update:tiers': [tiers: TierDraft[]];
    'update:pins': [pins: PinDraft[]];
    remove: [tier: TierDraft];
    preset: [id: string | number | object];
    refresh: [];
  }>();

  const problems = computed(() => tierProblems(props.tiers));
  const lowestKey = computed(() => lowestEnabledKey(props.tiers));
  const accountById = computed(
    () => new Map(props.accounts.map((account) => [account.accountId, account])),
  );
  const statusById = computed(
    () => new Map((props.status?.tiers ?? []).map((tier) => [tier.tierId, tier])),
  );
  const vendorReason = computed(() =>
    props.status ? (notServingReason(props.status, props.nativeTiers) ?? '') : '',
  );

  /** 实时状态读取的时刻，只显示时分秒 */
  function formatClock(value: string) {
    const date = new Date(value);
    return Number.isNaN(date.getTime()) ? value : date.toLocaleTimeString([], { hour12: false });
  }

  function accountName(accountId: string) {
    return accountById.value.get(accountId)?.email || accountId;
  }

  function warnedIds(code: string) {
    return new Set(
      props.warnings.filter((warning) => warning.code === code).flatMap((w) => w.accountIds),
    );
  }

  /** 每个号池（按行 key）的固定账号，带上固定不会生效的原因 */
  const pinsByTier = computed(() => {
    const notServing = warnedIds('MEMBER_NOT_SERVING_VENDOR');
    const exclusive = warnedIds('PIN_ON_EXCLUSIVE_RELAY');
    const result: Record<string, TierCardPin[]> = {};
    for (const pin of props.pins) {
      (result[pin.tierKey] ??= []).push({
        accountId: pin.accountId,
        name: accountName(pin.accountId),
        warning: notServing.has(pin.accountId)
          ? t('不属于该厂商的路由，固定无效')
          : exclusive.has(pin.accountId)
            ? t('是别的厂商的专用中转，固定无效')
            : '',
      });
    }
    return result;
  });

  const relaysByTier = computed(() => {
    const result: Record<string, { accountId: string; name: string }[]> = {};
    for (const relay of props.relays) {
      (result[relay.tierKey] ??= []).push({
        accountId: relay.member.accountId,
        name: accountName(relay.member.accountId),
      });
    }
    return result;
  });

  function targetsFor(tier: TierDraft) {
    return props.tiers
      .map((other, index) => ({
        key: other.key,
        label: `L${index + 1} · ${other.name.trim() || other.tierId}`,
      }))
      .filter((other) => other.key !== tier.key);
  }

  /* ---------- 号池 ---------- */

  function patch(index: number, change: Partial<TierDraft>) {
    emit(
      'update:tiers',
      props.tiers.map((tier, position) => (position === index ? { ...tier, ...change } : tier)),
    );
  }

  function move(from: number, to: number) {
    emit('update:tiers', moveItem(props.tiers, from, to));
  }

  const editor = reactive({ visible: false, tier: null as TierDraft | null });

  function openEditor(tier: TierDraft) {
    editor.tier = tier;
    editor.visible = true;
  }

  function addTier() {
    if (props.tiers.length >= MAX_TIERS) {
      ElMessage.warning(t('一个厂商最多 {p0} 个号池', { p0: MAX_TIERS }));
      return;
    }
    openEditor(newTier(props.tiers));
  }

  /* ---------- 拖动排序 ---------- */

  const dragKey = ref('');
  const dropKey = ref('');

  function onDragStart(event: DragEvent, tier: TierDraft) {
    dragKey.value = tier.key;
    if (!event.dataTransfer) return;
    event.dataTransfer.effectAllowed = 'move';
    event.dataTransfer.setData('text/plain', tier.tierId);
    const card = (event.currentTarget as HTMLElement | null)?.closest('.tier-card');
    if (card) event.dataTransfer.setDragImage(card, 24, 24);
  }

  function onDrop(target: TierDraft) {
    const from = props.tiers.findIndex((tier) => tier.key === dragKey.value);
    const to = props.tiers.findIndex((tier) => tier.key === target.key);
    dragKey.value = '';
    dropKey.value = '';
    if (from >= 0 && to >= 0 && from !== to) move(from, to);
  }

  function onDragEnd() {
    dragKey.value = '';
    dropKey.value = '';
  }

  /* ---------- 指定账号 ---------- */

  const pinDialog = reactive({ visible: false, tierKey: '' });

  function openPinDialog(tierKey: string) {
    pinDialog.tierKey = tierKey;
    pinDialog.visible = true;
  }

  function unpin(accountId: string) {
    emit(
      'update:pins',
      props.pins.filter((pin) => pin.accountId !== accountId),
    );
  }

  function movePin(accountId: string, tierKey: string) {
    emit(
      'update:pins',
      props.pins.map((pin) => (pin.accountId === accountId ? { ...pin, tierKey } : pin)),
    );
  }
</script>

<template>
  <section class="ladder">
    <TierSectionHead :title="t('号池')" doc="tiers">
      <span v-if="statusState === 'error'" class="ladder__live is-error" :title="statusError">
        {{ t('实时状态读取失败') }}
      </span>
      <span v-else-if="statusAt" class="ladder__live" :title="formatDateTime(statusAt)">
        <i />{{ t('实时 · {p0}', { p0: formatClock(statusAt) }) }}
      </span>
      <el-tooltip :content="t('刷新实时状态')" placement="top">
        <el-button
          text
          circle
          :icon="Refresh"
          :loading="statusRefreshing"
          :aria-label="t('刷新实时状态')"
          @click="emit('refresh')"
        />
      </el-tooltip>
      <el-dropdown v-if="presets.length" trigger="click" @command="emit('preset', $event)">
        <el-button :icon="MagicStick" :disabled="disabled">
          {{ t('套用预设') }}
          <el-icon class="el-icon--right"><ArrowDown /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item v-for="preset in presets" :key="preset.id" :command="preset.id">
              <span class="ladder__preset">
                <strong>{{ preset.title }}</strong>
                <small>{{ preset.description }}</small>
              </span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button
        type="primary"
        :icon="Plus"
        :disabled="disabled || tiers.length >= MAX_TIERS"
        @click="addTier"
      >
        {{ t('添加号池') }}
      </el-button>
    </TierSectionHead>

    <slot name="notice" />

    <ol v-if="tiers.length" class="ladder__list">
      <li
        v-for="(tier, index) in tiers"
        :key="tier.key"
        class="ladder__step"
        :class="{
          'is-dragging': dragKey === tier.key,
          'is-drop-target': !!dragKey && dropKey === tier.key && dragKey !== tier.key,
        }"
        @dragover.prevent="dragKey && (dropKey = tier.key)"
        @drop.prevent="onDrop(tier)"
      >
        <TierCard
          :tier="tier"
          :index="index"
          :count="tiers.length"
          :vendor="vendor"
          :lowest="tier.key === lowestKey"
          :placed="placed[tier.key]"
          :status="statusById.get(tier.tierId) ?? null"
          :vendor-reason="vendorReason"
          :window-minutes="windowMinutes"
          :pins="pinsByTier[tier.key] ?? []"
          :relays="relaysByTier[tier.key] ?? []"
          :targets="targetsFor(tier)"
          :problems="problems[tier.key]"
          :copy-enabled="copyEnabled"
          :disabled="disabled"
          @edit="openEditor(tier)"
          @remove="emit('remove', tier)"
          @move="move(index, $event)"
          @patch="patch(index, $event)"
          @add-pin="openPinDialog(tier.key)"
          @unpin="unpin"
          @move-pin="movePin"
          @drag-start="onDragStart($event, tier)"
          @drag-end="onDragEnd"
        />
        <span v-if="index < tiers.length - 1" class="ladder__link" aria-hidden="true">
          <el-icon><ArrowDown /></el-icon>
        </span>
      </li>
    </ol>

    <div v-else class="ladder__empty surface-card">
      <p>{{ t('还没有号池') }}</p>
      <div class="ladder__empty-actions">
        <el-dropdown v-if="presets.length" trigger="click" @command="emit('preset', $event)">
          <el-button :icon="MagicStick" :disabled="disabled">
            {{ t('套用预设') }}
            <el-icon class="el-icon--right"><ArrowDown /></el-icon>
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="preset in presets" :key="preset.id" :command="preset.id">
                <span class="ladder__preset">
                  <strong>{{ preset.title }}</strong>
                  <small>{{ preset.description }}</small>
                </span>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <el-button type="primary" :icon="Plus" :disabled="disabled" @click="addTier">
          {{ t('添加号池') }}
        </el-button>
      </div>
    </div>

    <TierEditDialog
      v-model:visible="editor.visible"
      :tiers="tiers"
      :tier="editor.tier"
      @confirm="emit('update:tiers', $event)"
    />
    <PinAddDialog
      v-model:visible="pinDialog.visible"
      :pins="pins"
      :tiers="tiers"
      :accounts="accounts"
      :relay-account-ids="relayAccountIds"
      :tier-key="pinDialog.tierKey"
      @update:pins="emit('update:pins', $event)"
    />
  </section>
</template>

<style scoped lang="scss">
  .ladder {
    min-width: 0;

    &__live {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: var(--kp-text-muted);
      font-variant-numeric: tabular-nums;

      i {
        width: 6px;
        height: 6px;
        border-radius: 50%;
        background: var(--kp-success);
        animation: ladder-live 2.4s ease-in-out infinite;
      }

      &.is-error {
        color: var(--el-color-warning);
      }
    }

    &__list {
      display: flex;
      flex-direction: column;
      margin: 0;
      padding: 0;
      list-style: none;
    }

    &__step {
      position: relative;
      border-radius: 10px;
      transition: opacity 0.16s ease;

      &.is-dragging {
        opacity: 0.45;
      }

      &.is-drop-target :deep(.tier-card) {
        border-color: var(--kp-primary);
        box-shadow: 0 0 0 2px var(--kp-primary-soft);
      }
    }

    &__link {
      display: grid;
      place-items: center;
      width: 34px;
      height: 22px;
      margin-left: 30px;
      color: var(--kp-text-muted);
      font-size: 13px;
    }

    &__preset {
      display: flex;
      flex-direction: column;
      gap: 2px;
      max-width: 340px;
      white-space: normal;
      line-height: 1.45;

      small {
        color: var(--kp-text-muted);
      }
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 14px;
      padding: 36px 16px;

      p {
        margin: 0;
        font-size: 14px;
        color: var(--kp-text-muted);
      }
    }

    &__empty-actions {
      display: flex;
      flex-wrap: wrap;
      justify-content: center;
      gap: 10px;
    }
  }

  @keyframes ladder-live {
    0%,
    100% {
      opacity: 1;
    }

    50% {
      opacity: 0.35;
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .ladder__live i {
      animation: none;
    }
  }
</style>
