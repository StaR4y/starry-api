<script setup lang="ts">
  /**
   * 门控：每个入口（Chat、Messages、Responses、Gemini）是否把请求派给这个厂商的中转，以及派给哪些 Key 的请求。
   * 状态是关闭 / 名单里的 Key / 所有 Key：每个对在代码里有自己的状态（未提供、试用中、已验证），门控只能开到它允许的
   * 程度——试用中的对只能对名单里的 Key 打开，已验证的才能对所有 Key。启用厂商的分级不会打开任何一个门控。
   *
   * 门控在号池配置的草稿里，随页面的「保存」一起写入（与号池同一个事务）；关闭门控是紧急开关：进行中的请求按开始时的
   * 计划完成，之后的请求不再派给中转。每个入口旁是最近的指标和被丢掉的请求特性（降级摘要），取自上层读到的状态。
   */
  import { computed, ref } from 'vue';
  import { Document } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { formatNumber } from '@/utils/format';
  import type {
    SourceTierEntryEndpoint,
    SourceTierGate,
    SourceTierGateState,
    SourceTierRuntime,
    SourceTierXpPair,
    SourceTierXpStatus,
  } from '@/api/sourceTiers';
  import type { ApiKey } from '@/types/api';
  import MetricStrip, { type StripMetric } from './MetricStrip.vue';
  import PairEvidenceDialog from './PairEvidenceDialog.vue';
  import TierSectionHead from './TierSectionHead.vue';
  import { formatPercent } from './tierStatusMeta';
  import {
    ENTRY_ENDPOINTS,
    MAX_GATE_KEYS,
    allowedGateStates,
    conversionRejectedPercent,
    entryInfo,
    estimatedPercent,
    figureTone,
    formatLatency,
    gateKeys,
    gateProblem,
    gateState,
    gateStateLabel,
    pairStatusHint,
    pairStatusLabel,
    pairStatusOf,
    setGate,
    successPercent,
    unbilledPercent,
    withheldPercent,
  } from './xpMeta';

  const props = defineProps<{
    vendor: string;
    gates: SourceTierGate[];
    runtime: SourceTierRuntime | null;
    /** 名单里可选的 API Key；读取失败时为空，名单里已有的 Key ID 仍然显示 */
    keys: ApiKey[];
    /** 这个厂商的中转状态（指标）；没有登记中转时为 null */
    xp: SourceTierXpStatus | null;
    windowMinutes: number;
    disabled?: boolean;
  }>();
  const emit = defineEmits<{ 'update:gates': [gates: SourceTierGate[]] }>();

  const evidenceVisible = ref(false);

  const rows = computed(() =>
    ENTRY_ENDPOINTS.map((entry) => {
      const status = pairStatusOf(props.runtime, props.vendor, entry);
      return {
        entry,
        info: entryInfo(entry),
        status,
        state: gateState(props.gates, entry),
        keys: gateKeys(props.gates, entry),
        allowed: allowedGateStates(status),
        problem: gateProblem(props.gates, entry, status),
        pair: props.xp?.pairs.find((pair) => pair.entryEndpoint === entry) ?? null,
        figures: figuresOf(props.xp?.pairs.find((pair) => pair.entryEndpoint === entry) ?? null),
      };
    }),
  );
  const anyOffered = computed(() => rows.value.some((row) => row.status !== 'NOT_OFFERED'));

  const keyById = computed(() => new Map(props.keys.map((key) => [key.keyId, key])));

  function keyLabel(keyId: string) {
    const key = keyById.value.get(keyId);
    if (!key) return keyId;
    return key.keyPrefix ? `${key.name} · ${key.keyPrefix}…` : key.name;
  }

  const STATES: SourceTierGateState[] = ['OFF', 'KEYS', 'ON'];

  function setState(entry: SourceTierEntryEndpoint, value: string | number | boolean | undefined) {
    const state = STATES.find((candidate) => candidate === value);
    if (state) emit('update:gates', setGate(props.gates, entry, { state }));
  }

  function setKeys(entry: SourceTierEntryEndpoint, allowKeyIds: string[]) {
    emit('update:gates', setGate(props.gates, entry, { allowKeyIds }));
  }

  /** 门控打开时，名单里的 Key 数；没有名单的 ON 不用 */
  function listed(row: { state: SourceTierGateState; keys: string[] }) {
    return row.state === 'KEYS' ? row.keys.length : null;
  }

  /** 该入口最近的指标：没有尝试时为 null */
  function figuresOf(pair: SourceTierXpPair | null): StripMetric[] | null {
    if (!pair || pair.figures.attempts <= 0) return null;
    const figures = pair.figures;
    const success = successPercent(figures);
    const estimated = estimatedPercent(figures);
    const unbilled = unbilledPercent(figures);
    const withheld = withheldPercent(figures);
    const rejected = conversionRejectedPercent(figures);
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
        key: 'unbilled',
        label: t('中断'),
        value: formatPercent(unbilled),
        tone: figureTone('unbilled', unbilled),
        hint: t('中转可能已经生成、没人付费的中断占全部尝试的比例，由你承担'),
      },
      {
        key: 'withheld',
        label: t('扣下'),
        value: formatPercent(withheld),
        tone: figureTone('withheld', withheld),
        hint: t(
          '网关把中转的应答扣下（内容过滤，或在网关自己的输出上限处丢了调用）：没人为它付费，由你承担；不是中转的故障',
        ),
      },
      {
        key: 'rejected',
        label: t('转换被拒'),
        value: formatPercent(rejected),
        tone: figureTone('conversionRejected', rejected),
        hint: t('中转拒绝了转换后的请求的比例'),
      },
      { key: 'p95', label: 'p95', value: formatLatency(figures.p95Ms) },
    ];
  }
</script>

<template>
  <section class="gates">
    <TierSectionHead :title="t('门控')" doc="gates">
      <el-button :icon="Document" @click="evidenceVisible = true">{{ t('升级证据') }}</el-button>
    </TierSectionHead>

    <el-alert
      v-if="!anyOffered"
      class="gates__alert"
      type="info"
      show-icon
      :closable="false"
      :title="t('当前版本没有为这个厂商提供任何入口，门控暂时都打不开。')"
    />

    <div class="gates__list" role="list" :aria-label="t('门控')">
      <article
        v-for="row in rows"
        :key="row.entry"
        class="gate surface-card"
        role="listitem"
        :class="{ 'is-off': row.status === 'NOT_OFFERED' }"
      >
        <header class="gate__head">
          <div class="gate__entry">
            <strong>{{ row.info.title }}</strong>
            <el-tooltip :content="pairStatusHint(row.status)" placement="top">
              <span class="gate__pair" :class="`is-${row.status.toLowerCase()}`" tabindex="0">
                {{ pairStatusLabel(row.status) }}
              </span>
            </el-tooltip>
            <small>{{ row.info.clients }}</small>
          </div>

          <el-radio-group
            :model-value="row.state"
            size="small"
            :disabled="disabled || row.status === 'NOT_OFFERED'"
            :aria-label="row.info.title"
            @update:model-value="setState(row.entry, $event)"
          >
            <el-radio-button
              v-for="state in STATES"
              :key="state"
              :value="state"
              :label="state"
              :disabled="!row.allowed.includes(state)"
            >
              {{ gateStateLabel(state) }}
            </el-radio-button>
          </el-radio-group>
        </header>

        <div v-if="row.state === 'KEYS' || row.keys.length" class="gate__keys">
          <el-select
            :model-value="row.keys"
            multiple
            filterable
            collapse-tags
            collapse-tags-tooltip
            :max-collapse-tags="4"
            :multiple-limit="MAX_GATE_KEYS"
            :disabled="disabled || row.status === 'NOT_OFFERED'"
            :placeholder="t('选择名单里的 Key')"
            :no-data-text="t('没有可选的 API Key')"
            :aria-label="t('名单里的 Key')"
            @update:model-value="setKeys(row.entry, $event)"
          >
            <el-option
              v-for="key in keys"
              :key="key.keyId"
              :value="key.keyId"
              :label="keyLabel(key.keyId)"
              :disabled="!key.enabled && !row.keys.includes(key.keyId)"
            >
              <span class="gate__option">
                <span>{{ key.name }}</span>
                <small>{{ key.keyPrefix }}</small>
              </span>
            </el-option>
            <!-- 名单里已有、但已经不在 Key 列表里的 ID（Key 被删除或读取失败）保留显示 -->
            <el-option
              v-for="keyId in row.keys.filter((id) => !keyById.has(id))"
              :key="keyId"
              :value="keyId"
              :label="keyId"
            />
          </el-select>
          <small v-if="listed(row) !== null" class="gate__count">
            {{ listed(row) }} / {{ MAX_GATE_KEYS }}
          </small>
        </div>

        <p v-if="row.problem" class="gate__problem">{{ row.problem }}</p>

        <div v-if="row.status !== 'NOT_OFFERED'" class="gate__figures">
          <span class="gate__window">{{ t('最近 {p0} 分钟', { p0: windowMinutes }) }}</span>
          <MetricStrip v-if="row.figures" :metrics="row.figures" />
          <span v-else class="gate__none">{{ t('没有发给中转的尝试') }}</span>
          <p v-if="row.pair?.degradedFeatures.length" class="gate__features">
            {{ t('丢掉的请求特性：') }}
            {{
              row.pair.degradedFeatures.map((item) => `${item.feature} × ${item.count}`).join('，')
            }}
          </p>
        </div>
      </article>
    </div>

    <PairEvidenceDialog v-model:visible="evidenceVisible" />
  </section>
</template>

<style scoped lang="scss">
  .gates {
    min-width: 0;

    &__alert {
      margin-bottom: 10px;
    }

    &__list {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(min(100%, 440px), 1fr));
      gap: 10px;
    }
  }

  .gate {
    display: flex;
    flex-direction: column;
    gap: 10px;
    min-width: 0;
    padding: 14px 18px;

    &.is-off {
      opacity: 0.6;
    }

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-start;
      justify-content: space-between;
      gap: 10px 16px;
    }

    &__entry {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 4px 8px;
      min-width: 0;

      strong {
        font-size: 14.5px;
        font-weight: 600;
        color: var(--kp-text);
      }

      small {
        flex-basis: 100%;
        font-size: 12px;
        color: var(--kp-text-muted);
      }
    }

    &__pair {
      padding: 1px 8px;
      border-radius: 999px;
      font-size: 11.5px;
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);
      cursor: help;

      &.is-experimental {
        color: color-mix(in srgb, var(--kp-warning) 75%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-warning) 16%, transparent);
      }

      &.is-verified {
        color: color-mix(in srgb, var(--kp-success) 75%, var(--kp-text));
        background: color-mix(in srgb, var(--kp-success) 16%, transparent);
      }
    }

    &__keys {
      display: flex;
      align-items: center;
      gap: 10px;

      .el-select {
        flex: 1 1 auto;
        min-width: 0;
      }
    }

    &__count {
      flex: 0 0 auto;
      font-size: 12px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__option {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 12px;

      small {
        color: var(--kp-text-muted);
      }
    }

    &__problem {
      margin: 0;
      font-size: 12.5px;
      color: var(--el-color-danger);
    }

    &__figures {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 22px;
      padding-top: 10px;
      border-top: 1px solid var(--kp-divider);
    }

    &__window,
    &__none {
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__features {
      flex-basis: 100%;
      margin: 0;
      font-size: 12px;
      color: var(--kp-text-secondary);
    }
  }
</style>
