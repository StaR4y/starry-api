<script setup lang="ts">
  /**
   * 号池阶梯里的一张卡片：上面是号池本身（级别、名称、标识、系数、此刻是否在服务、两个常用开关），
   * 下面是它收下的类别、账号的实时分层与最近的服务次数、手动指定到这里的账号和登记在这里的中转。
   *
   * 名称、标识、系数和类别在编辑对话框里改；卡片只交回事件，草稿由上层持有。实时状态按标识对应已保存的号池，
   * 新加的或刚改了标识的号池在保存前没有状态。
   */
  import { computed } from 'vue';
  import { ElMessage } from 'element-plus';
  import {
    ArrowDown,
    CopyDocument,
    Delete,
    Edit,
    MoreFilled,
    Plus,
    Rank,
    Top,
    Bottom,
  } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import type { AllocationCategory } from '@/api/allocationDefaults';
  import type { SourceTierTierStatus } from '@/api/sourceTiers';
  import { copyText } from '@/utils/clipboard';
  import { formatNumber } from '@/utils/format';
  import { categoryMeta } from '../allocation/allocationMeta';
  import {
    formatFactor,
    suffixExample,
    type TierDraft,
    type TierProblems,
  } from './sourceTiersMeta';
  import {
    LAYERS,
    layerCount,
    layerHint,
    layerLabel,
    layerSegments,
    layerTotal,
  } from './tierStatusMeta';

  export interface TierCardPin {
    accountId: string;
    name: string;
    /** 固定不会生效的原因（按已保存的配置）；没有问题时为空 */
    warning: string;
  }

  const props = defineProps<{
    tier: TierDraft;
    index: number;
    count: number;
    vendor: string;
    /** 最低一级启用的号池：没有被类别或指定收下的账号落在这里 */
    lowest: boolean;
    /** 已保存配置里这个号池收下的启用账号数；没保存过的号池没有 */
    placed?: number;
    status: SourceTierTierStatus | null;
    /** 厂商此刻没有按号池服务的原因；在服务时为空 */
    vendorReason: string;
    windowMinutes: number;
    pins: TierCardPin[];
    relays: { accountId: string; name: string }[];
    /** 固定账号可以挪去的号池 */
    targets: { key: string; label: string }[];
    problems?: TierProblems;
    copyEnabled: boolean;
    disabled?: boolean;
  }>();
  const emit = defineEmits<{
    edit: [];
    remove: [];
    move: [to: number];
    patch: [change: Partial<TierDraft>];
    'add-pin': [];
    unpin: [accountId: string];
    'move-pin': [accountId: string, tierKey: string];
    'drag-start': [event: DragEvent];
    'drag-end': [];
  }>();

  const categories = computed(() =>
    props.tier.memberCategories.map((category: AllocationCategory) => categoryMeta(category).title),
  );
  const problemText = computed(
    () => props.problems?.name || props.problems?.id || props.problems?.factor || '',
  );

  /** 卡片右上角的状态：停用、还没保存、在服务、不在服务 */
  const state = computed(() => {
    if (!props.tier.enabled) return { tone: 'off', label: t('已停用'), hint: '' };
    if (!props.status) return { tone: 'idle', label: t('未保存'), hint: t('保存后显示实时状态') };
    if (props.status.serves) return { tone: 'on', label: t('服务中'), hint: '' };
    return {
      tone: 'idle',
      label: t('未服务'),
      hint: props.vendorReason || t('没有就绪的账号'),
    };
  });

  const total = computed(() => (props.status ? layerTotal(props.status.accounts) : 0));
  const segments = computed(() => (props.status ? layerSegments(props.status.accounts) : []));
  const legend = computed(() =>
    props.status
      ? LAYERS.filter((key) => layerCount(props.status!.accounts, key) > 0).map((key) => ({
          key,
          label: layerLabel(key),
          hint: layerHint(key),
          count: layerCount(props.status!.accounts, key),
        }))
      : [],
  );

  function onCommand(command: string) {
    if (command === 'up') emit('move', props.index - 1);
    else if (command === 'down') emit('move', props.index + 1);
    else if (command === 'remove') emit('remove');
  }

  function onPinCommand(accountId: string, command: string) {
    if (command === '__unpin__') emit('unpin', accountId);
    else emit('move-pin', accountId, command);
  }

  async function copySuffix() {
    if (!props.copyEnabled || props.problems?.id) return;
    const text = suffixExample(props.vendor, props.tier.tierId);
    try {
      await copyText(text);
      ElMessage.success(t('已复制 {p0}', { p0: text }));
    } catch {
      ElMessage.error(t('复制失败，请手动复制'));
    }
  }
</script>

<template>
  <article
    class="tier-card surface-card"
    :class="{ 'is-off': !tier.enabled, 'is-invalid': !!problemText }"
  >
    <header class="tier-card__head">
      <span
        class="tier-card__handle"
        draggable="true"
        :title="t('拖动调整级别')"
        @dragstart="emit('drag-start', $event)"
        @dragend="emit('drag-end')"
      >
        <el-icon><Rank /></el-icon>
      </span>
      <span class="tier-card__level" :class="{ 'is-first': index === 0 }">L{{ index + 1 }}</span>

      <div class="tier-card__identity">
        <strong class="tier-card__name" :title="tier.name">{{
          tier.name.trim() || tier.tierId
        }}</strong>
        <el-tooltip
          :content="
            copyEnabled
              ? t('复制「模型@标识」写法')
              : t('当前版本还不支持用「模型@标识」指定号池，这个写法暂时不会生效')
          "
          placement="top"
        >
          <button
            type="button"
            class="tier-card__id"
            :disabled="!copyEnabled || !!problems?.id"
            @click="copySuffix"
          >
            @{{ tier.tierId }}
            <el-icon><CopyDocument /></el-icon>
          </button>
        </el-tooltip>
        <span class="tier-card__factor" :title="t('价格系数')">
          ×{{ formatFactor(tier.priceFactor) }}
        </span>
        <el-tooltip :disabled="!state.hint" :content="state.hint" placement="top">
          <span
            class="tier-card__state"
            :class="`is-${state.tone}`"
            :tabindex="state.hint ? 0 : -1"
          >
            <i />{{ state.label }}
          </span>
        </el-tooltip>
      </div>

      <div class="tier-card__controls">
        <label class="tier-card__switch">
          <span>{{ t('用户可选') }}</span>
          <el-switch
            size="small"
            :model-value="tier.userSelectable"
            :disabled="disabled"
            :aria-label="t('用户可选')"
            @update:model-value="emit('patch', { userSelectable: Boolean($event) })"
          />
        </label>
        <label class="tier-card__switch">
          <span>{{ t('启用') }}</span>
          <el-switch
            size="small"
            :model-value="tier.enabled"
            :disabled="disabled"
            :aria-label="t('启用')"
            @update:model-value="emit('patch', { enabled: Boolean($event) })"
          />
        </label>
        <el-tooltip :content="t('编辑号池')" placement="top">
          <el-button
            text
            circle
            :icon="Edit"
            :disabled="disabled"
            :aria-label="t('编辑号池')"
            @click="emit('edit')"
          />
        </el-tooltip>
        <el-dropdown trigger="click" :disabled="disabled" @command="onCommand">
          <el-button
            text
            circle
            :icon="MoreFilled"
            :disabled="disabled"
            :aria-label="t('更多操作')"
          />
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="up" :icon="Top" :disabled="index === 0">
                {{ t('上移') }}
              </el-dropdown-item>
              <el-dropdown-item command="down" :icon="Bottom" :disabled="index === count - 1">
                {{ t('下移') }}
              </el-dropdown-item>
              <el-dropdown-item command="remove" :icon="Delete" divided class="tier-card__danger">
                {{ t('删除号池') }}
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </header>

    <p v-if="problemText" class="tier-card__problem">{{ problemText }}</p>

    <dl class="tier-card__body">
      <div class="tier-card__row">
        <dt>{{ t('收下') }}</dt>
        <dd class="tier-card__tags">
          <el-tag
            v-for="title in categories"
            :key="title"
            size="small"
            effect="plain"
            disable-transitions
          >
            {{ title }}
          </el-tag>
          <el-tag v-if="lowest" size="small" type="info" effect="plain" disable-transitions>
            {{ t('未归类账号') }}
          </el-tag>
          <span v-if="!categories.length && !lowest" class="tier-card__muted">
            {{ t('只收指定的账号') }}
          </span>
        </dd>
      </div>

      <div class="tier-card__row">
        <dt>{{ t('账号') }}</dt>
        <dd class="tier-card__accounts">
          <strong class="tier-card__count">{{
            placed === undefined ? '—' : formatNumber(placed)
          }}</strong>
          <template v-if="status && total > 0">
            <span
              class="layer-bar"
              role="img"
              :aria-label="legend.map((item) => `${item.label} ${item.count}`).join('，')"
            >
              <i
                v-for="segment in segments"
                :key="segment.key"
                :class="`layer-${segment.key}`"
                :style="{ width: `${segment.percent}%` }"
              />
            </span>
            <span class="layer-legend">
              <el-tooltip
                v-for="item in legend"
                :key="item.key"
                :content="item.hint"
                placement="top"
              >
                <span class="layer-legend__item" :class="`layer-${item.key}`" tabindex="0">
                  <i />{{ item.label }} {{ item.count }}
                </span>
              </el-tooltip>
            </span>
          </template>
          <span v-if="status" class="tier-card__recent">
            {{ t('{p0} 分钟', { p0: windowMinutes }) }}
            <span>{{ t('服务 {p0}', { p0: formatNumber(status.served) }) }}</span>
            <small v-if="status.servedPinned > 0">
              {{ t('（指定 {p0}）', { p0: formatNumber(status.servedPinned) }) }}
            </small>
            <span :class="{ 'is-danger': status.failed > 0 }">
              {{ t('失败 {p0}', { p0: formatNumber(status.failed) }) }}
            </span>
          </span>
        </dd>
      </div>

      <div class="tier-card__row">
        <dt>{{ t('指定') }}</dt>
        <dd class="tier-card__tags">
          <el-dropdown
            v-for="pin in pins"
            :key="pin.accountId"
            trigger="click"
            :disabled="disabled"
            @command="onPinCommand(pin.accountId, $event)"
          >
            <span
              class="pin-chip"
              :class="{ 'is-warning': !!pin.warning }"
              :title="pin.warning || pin.name"
              tabindex="0"
            >
              {{ pin.name }}
              <el-icon><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-for="target in targets" :key="target.key" :command="target.key">
                  {{ t('移到 {p0}', { p0: target.label }) }}
                </el-dropdown-item>
                <el-dropdown-item command="__unpin__" :divided="targets.length > 0">
                  {{ t('取消指定') }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <span
            v-for="relay in relays"
            :key="relay.accountId"
            class="pin-chip is-relay"
            :title="relay.name"
          >
            {{ t('中转') }} · {{ relay.name }}
          </span>
          <el-button
            class="tier-card__add"
            size="small"
            text
            :icon="Plus"
            :disabled="disabled"
            @click="emit('add-pin')"
          >
            {{ t('指定账号') }}
          </el-button>
        </dd>
      </div>
    </dl>
  </article>
</template>

<style scoped lang="scss">
  .tier-card {
    container: tier-card / inline-size;
    padding: 14px 18px 12px;
    transition:
      opacity 0.16s ease,
      box-shadow 0.16s ease,
      border-color 0.16s ease;

    &.is-off {
      opacity: 0.62;
    }

    &.is-invalid {
      border-color: var(--el-color-danger);
    }

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 12px;
      min-width: 0;
    }

    &__handle {
      display: inline-grid;
      place-items: center;
      width: 18px;
      height: 28px;
      margin-left: -6px;
      color: var(--kp-text-muted);
      cursor: grab;
      user-select: none;

      &:active {
        cursor: grabbing;
      }
    }

    &__level {
      display: inline-grid;
      place-items: center;
      min-width: 34px;
      height: 26px;
      padding: 0 8px;
      border-radius: 7px;
      font-size: 12.5px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
      color: var(--kp-primary);
      background: var(--kp-primary-soft);

      &.is-first {
        color: #fff;
        background: var(--kp-brand-gradient);
      }
    }

    &__identity {
      display: flex;
      flex: 1 1 260px;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 12px;
      min-width: 0;
    }

    &__name {
      overflow: hidden;
      max-width: 100%;
      font-size: 15px;
      font-weight: 600;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    &__id {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 2px 6px;
      border: 0;
      border-radius: 6px;
      font-family: var(--el-font-family-monospace, ui-monospace, SFMono-Regular, Menlo, monospace);
      font-size: 12px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);
      cursor: pointer;

      .el-icon {
        font-size: 12px;
        opacity: 0.6;
      }

      &:hover:not(:disabled) {
        color: var(--kp-primary);
        background: var(--kp-primary-soft);
      }

      &:disabled {
        cursor: default;

        .el-icon {
          display: none;
        }
      }
    }

    &__factor {
      font-size: 13px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-secondary);
    }

    &__state {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 2px 9px;
      border-radius: 999px;
      font-size: 12px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);

      i {
        width: 7px;
        height: 7px;
        border-radius: 50%;
        background: var(--kp-text-muted);
      }

      &.is-on {
        color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-success) 14%, transparent);

        i {
          background: var(--kp-success);
          box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 22%, transparent);
        }
      }
    }

    &__controls {
      display: flex;
      align-items: center;
      gap: 4px 14px;
      margin-left: auto;

      .el-button {
        margin: 0;
      }
    }

    &__switch {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      white-space: nowrap;
      cursor: pointer;
    }

    &__problem {
      margin: 8px 0 0;
      font-size: 12.5px;
      color: var(--el-color-danger);
    }

    &__body {
      display: grid;
      gap: 8px;
      margin: 12px 0 0;
      padding-top: 12px;
      border-top: 1px solid var(--kp-divider);
    }

    &__row {
      display: grid;
      grid-template-columns: 44px minmax(0, 1fr);
      align-items: center;
      gap: 12px;
      min-height: 26px;

      dt {
        font-size: 12px;
        color: var(--kp-text-muted);
      }

      dd {
        margin: 0;
        min-width: 0;
      }
    }

    &__tags {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
    }

    &__muted {
      font-size: 12.5px;
      color: var(--kp-text-muted);
    }

    &__accounts {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px 14px;
    }

    &__count {
      min-width: 20px;
      font-size: 15px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text);
    }

    &__recent {
      display: inline-flex;
      flex-wrap: wrap;
      align-items: baseline;
      gap: 4px 8px;
      margin-left: auto;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);

      span {
        color: var(--kp-text-secondary);
      }

      .is-danger {
        color: var(--kp-danger);
      }
    }

    &__add {
      color: var(--kp-text-muted);
    }

    :deep(.tier-card__danger) {
      color: var(--el-color-danger);
    }
  }

  .pin-chip {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    max-width: 240px;
    padding: 2px 8px;
    border: 1px solid var(--el-border-color);
    border-radius: 6px;
    overflow: hidden;
    font-size: 12px;
    line-height: 18px;
    color: var(--kp-text-secondary);
    text-overflow: ellipsis;
    white-space: nowrap;
    cursor: pointer;

    .el-icon {
      flex: 0 0 auto;
      font-size: 10px;
      opacity: 0.6;
    }

    &:hover {
      border-color: var(--kp-primary);
      color: var(--kp-primary);
    }

    &.is-warning {
      border-color: color-mix(in srgb, var(--el-color-warning) 60%, transparent);
      color: var(--el-color-warning);
    }

    &.is-relay {
      border-style: dashed;
      cursor: default;

      &:hover {
        border-color: var(--el-border-color);
        color: var(--kp-text-secondary);
      }
    }
  }

  .layer-bar {
    display: inline-flex;
    width: 120px;
    height: 6px;
    overflow: hidden;
    border-radius: 999px;
    background: color-mix(in srgb, var(--kp-text-muted) 18%, transparent);

    i {
      height: 100%;
      background: var(--layer-color);
    }
  }

  .layer-legend {
    display: inline-flex;
    flex-wrap: wrap;
    gap: 4px 10px;

    &__item {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-secondary);
      cursor: help;

      i {
        width: 7px;
        height: 7px;
        border-radius: 2px;
        background: var(--layer-color);
      }
    }
  }

  .layer-ready {
    --layer-color: var(--kp-success);
  }

  .layer-busy {
    --layer-color: var(--kp-warning);
  }

  .layer-resting {
    --layer-color: var(--el-color-info);
  }

  .layer-unavailable {
    --layer-color: var(--kp-danger);
  }

  .layer-unopened {
    --layer-color: var(--el-color-primary);
  }

  .layer-disabled {
    --layer-color: var(--kp-text-muted);
  }

  @container tier-card (max-width: 560px) {
    .tier-card__controls {
      width: 100%;
      justify-content: flex-end;
    }

    .tier-card__recent {
      margin-left: 0;
    }
  }
</style>
