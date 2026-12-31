<script setup lang="ts">
  import { t } from '@/i18n';
  import { computed, ref, watch, type CSSProperties } from 'vue';
  import { Trophy } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import ProviderLogo from '@/components/ProviderLogo.vue';
  import ModelRadarPanel from '@/views/model-ranking/components/ModelRadarPanel.vue';
  import { systemApi } from '@/api';
  import type {
    ModelRankingBenchmark,
    ModelRankingBoardBenchmark,
    ModelRankingSnapshot,
  } from '@/types/api';
  import { getProviderTheme } from '@/utils/providerBrand';
  import { webHost, webLink } from '@/utils/webLink';

  type BarStyle = CSSProperties & Record<`--${string}`, string>;

  interface BenchmarkConfig {
    label: string;
    fallbackTitle: string;
  }

  const props = defineProps<{ benchmark: ModelRankingBenchmark }>();
  const benchmarkConfigs = computed<Record<ModelRankingBenchmark, BenchmarkConfig>>(() => ({
    programbench: {
      label: 'ProgramBench',
      fallbackTitle: 'ProgramBench Leaderboard',
    },
    radar: {
      label: t('模型六维图'),
      fallbackTitle: t('AIHOT 大模型综合榜'),
    },
    frontierbench: {
      label: 'FrontierBench',
      fallbackTitle: 'Terminal-Bench 3.0 Leaderboard',
    },
  }));

  const snapshot = ref<ModelRankingSnapshot | null>(null);
  const loading = ref(true);
  const error = ref('');
  const chartKey = ref(0);
  const selectedOrg = ref('ALL');

  const benchmarkConfig = computed(() => benchmarkConfigs.value[props.benchmark]);
  const isRadar = computed(() => props.benchmark === 'radar');
  const isProgramBench = computed(() => props.benchmark === 'programbench');

  const organizations = computed(() => {
    const seen = new Map<string, number>();
    for (const entry of snapshot.value?.entries ?? []) {
      const org = entry.organization?.trim() || 'Other';
      seen.set(org, (seen.get(org) ?? 0) + 1);
    }
    return Array.from(seen.entries())
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .map(([name, count]) => ({ name, count }));
  });

  const visibleEntries = computed(() => {
    const entries = snapshot.value?.entries ?? [];
    if (selectedOrg.value === 'ALL') return entries;
    return entries.filter((entry) => (entry.organization?.trim() || 'Other') === selectedOrg.value);
  });

  const chartMax = computed(() => {
    const scores = visibleEntries.value.flatMap((entry) => [
      entry.score,
      entry.secondaryScore ?? 0,
    ]);
    if (scores.length === 0) return 10;
    return Math.max(10, Math.ceil(Math.max(...scores) / 10) * 10);
  });
  const axisTicks = computed(() =>
    Array.from({ length: chartMax.value / 10 + 1 }, (_, index) => index * 10),
  );
  const gridStyle = computed<BarStyle>(() => ({
    '--grid-size': `${100 / Math.max(1, axisTicks.value.length - 1)}%`,
  }));
  const benchmarkTitle = computed(() =>
    (snapshot.value?.title || benchmarkConfig.value.fallbackTitle).replace(/\s+Leaderboard$/i, ''),
  );

  const sourceLink = computed(() => webLink(snapshot.value?.sourceUrl));

  async function loadRanking() {
    selectedOrg.value = 'ALL';
    if (props.benchmark === 'radar') {
      loading.value = false;
      error.value = '';
      snapshot.value = null;
      return;
    }
    const board: ModelRankingBoardBenchmark = props.benchmark;
    loading.value = true;
    error.value = '';
    snapshot.value = null;
    try {
      const payload = await systemApi.modelRanking(board);
      if (!Array.isArray(payload.entries)) throw new Error('INVALID_DATA');
      snapshot.value = {
        ...payload,
        title: payload.title || benchmarkConfig.value.fallbackTitle,
        entries: payload.entries.slice(0, 12),
      };
      chartKey.value += 1;
    } catch {
      error.value = t('天梯数据暂时无法载入');
    } finally {
      loading.value = false;
    }
  }

  function hasSecondaryScore(entry: ModelRankingSnapshot['entries'][number]) {
    return entry.secondaryScore != null;
  }

  function barStyle(entry: ModelRankingSnapshot['entries'][number], index: number): BarStyle {
    const theme = getProviderTheme(entry.organization || entry.model);
    return {
      '--bar-width': `${Math.min(100, (entry.score / chartMax.value) * 100)}%`,
      '--secondary-width': `${Math.min(
        100,
        ((entry.secondaryScore ?? 0) / chartMax.value) * 100,
      )}%`,
      '--bar-color': isProgramBench.value ? '#3e74c8' : theme.color,
      '--bar-end': isProgramBench.value ? '#6492e8' : theme.secondary,
      '--secondary-color': '#23a181',
      '--brand-color': theme.color,
      '--brand-soft': theme.softBg,
      '--bar-delay': `${Math.min(index * 40, 320)}ms`,
    };
  }

  function scoreText(score: number) {
    return `${score.toFixed(1)}%`;
  }

  watch(() => props.benchmark, loadRanking, { immediate: true });
</script>

<template>
  <section class="ranking-page">
    <PageSection :title="benchmarkConfig.label" :subtitle="t('每日更新')" :icon="Trophy">
      <template #actions>
        <nav class="ranking-page__benchmarks" :aria-label="t('模型基准榜单')">
          <router-link :to="{ name: 'model-ranking-programbench' }">ProgramBench</router-link>
          <router-link :to="{ name: 'model-ranking-radar' }">{{ t('模型六维图') }}</router-link>
          <router-link :to="{ name: 'model-ranking-frontierbench' }">FrontierBench</router-link>
        </nav>
      </template>

      <ModelRadarPanel v-if="isRadar" />

      <template v-else>
        <div class="ranking-page__subbar">
          <p v-if="snapshot || benchmarkTitle !== benchmarkConfig.label" class="ranking-page__meta">
            {{ benchmarkTitle }}
            <template v-if="sourceLink">
              · {{ t('数据来源') }}
              <a :href="sourceLink" target="_blank" rel="noreferrer">{{ webHost(sourceLink) }}</a>
            </template>
          </p>

          <div
            v-if="organizations.length > 1"
            class="ranking-page__filters"
            role="group"
            :aria-label="t('按厂商筛选')"
          >
            <button
              type="button"
              class="vendor-filter"
              :class="{ 'is-active': selectedOrg === 'ALL' }"
              :aria-pressed="selectedOrg === 'ALL'"
              @click="selectedOrg = 'ALL'"
            >
              {{ t('全部') }}
            </button>
            <button
              v-for="org in organizations"
              :key="org.name"
              type="button"
              class="vendor-filter"
              :class="{ 'is-active': selectedOrg === org.name }"
              :aria-pressed="selectedOrg === org.name"
              @click="selectedOrg = org.name"
            >
              <ProviderLogo :provider="org.name" :size="20" variant="vivid" />
              <span>{{ org.name }}</span>
            </button>
          </div>
        </div>

        <div class="ranking-chart">
          <div
            v-if="loading && !snapshot"
            class="ranking-chart__skeleton"
            :aria-label="t('正在载入天梯')"
          >
            <div v-for="index in 9" :key="index" class="skeleton-row">
              <span />
              <span />
              <span :style="{ width: `${88 - index * 6}%` }" />
            </div>
          </div>

          <div v-else-if="error && !snapshot" class="ranking-chart__error">
            <span>{{ error }}</span>
            <el-button text @click="loadRanking">{{ t('重试') }}</el-button>
          </div>

          <div v-else-if="snapshot" :key="`${chartKey}-${selectedOrg}`" class="ranking-chart__content">
            <div v-if="isProgramBench" class="chart-legend" :aria-label="t('ProgramBench 指标')">
              <span><i class="is-primary" aria-hidden="true" />{{ t('已解决') }}</span>
              <span><i class="is-secondary" aria-hidden="true" />{{ t('接近解决') }}</span>
            </div>

            <div class="chart-head">
              <span class="chart-head__rank">{{ t('排名') }}</span>
              <span>{{ t('模型 / 厂商') }}</span>
              <div class="chart-axis">
                <span v-for="tick in axisTicks" :key="tick">{{ tick }}%</span>
              </div>
            </div>

            <div class="chart-rows">
              <article
                v-for="(entry, index) in visibleEntries"
                :key="`${entry.rank}-${entry.model}`"
                class="chart-row"
                :class="{ 'is-podium': entry.rank <= 3 }"
                :style="barStyle(entry, index)"
              >
                <span class="chart-row__rank" :class="`is-rank-${Math.min(entry.rank, 4)}`">
                  {{ String(entry.rank).padStart(2, '0') }}
                </span>

                <div class="chart-row__identity">
                  <ProviderLogo
                    :provider="entry.organization || entry.model"
                    :size="38"
                    variant="vivid"
                  />
                  <div class="chart-row__identity-text">
                    <strong>{{ entry.model }}</strong>
                    <div class="chart-row__org-line">
                      <span class="chart-row__org-pill">{{ entry.organization }}</span>
                      <span v-if="entry.agent" class="chart-row__agent">{{ entry.agent }}</span>
                    </div>
                  </div>
                </div>

                <div class="chart-row__mobile-scores">
                  <strong class="is-primary">{{ scoreText(entry.score) }}</strong>
                  <strong v-if="hasSecondaryScore(entry)" class="is-secondary">
                    {{ scoreText(entry.secondaryScore ?? 0) }}
                  </strong>
                </div>

                <div
                  class="chart-row__plot"
                  :class="{ 'is-dual': hasSecondaryScore(entry) }"
                  :style="gridStyle"
                >
                  <div class="chart-row__metric is-primary">
                    <div class="chart-row__bar" />
                    <strong class="chart-row__score is-primary">{{ scoreText(entry.score) }}</strong>
                  </div>
                  <div v-if="hasSecondaryScore(entry)" class="chart-row__metric is-secondary">
                    <div class="chart-row__bar is-secondary" />
                    <strong class="chart-row__score is-secondary">
                      {{ scoreText(entry.secondaryScore ?? 0) }}
                    </strong>
                  </div>
                </div>
              </article>
            </div>
          </div>
        </div>
      </template>
    </PageSection>
  </section>
</template>

<style scoped lang="scss">
  .ranking-page {
    overflow: hidden;

    &__subbar {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 10px 16px;
      margin-bottom: 14px;
    }

    &__meta {
      margin: 0;
      color: var(--kp-text-muted);
      font-size: 12.5px;

      a {
        color: inherit;
        text-decoration: underline;
        text-underline-offset: 2px;

        &:hover {
          color: var(--kp-primary);
        }
      }
    }

    &__filters {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }

    &__benchmarks {
      display: inline-flex;
      flex: 0 0 auto;
      gap: 3px;
      padding: 3px;
      border: 1px solid rgba(15, 23, 42, 0.07);
      border-radius: 9px;
      background: rgba(76, 91, 116, 0.07);

      a {
        min-width: 108px;
        padding: 8px 14px;
        border-radius: 7px;
        color: #6b778c;
        font-size: 12.5px;
        font-weight: 600;
        line-height: 1;
        text-align: center;
        text-decoration: none;
        white-space: nowrap;
        transition:
          color 0.2s ease,
          background-color 0.2s ease,
          box-shadow 0.2s ease,
          transform 0.2s ease;

        &:hover {
          color: #2f405c;
        }

        &:active {
          transform: scale(0.98);
        }

        &.router-link-active {
          color: #2753a6;
          background: rgba(255, 255, 255, 0.96);
          box-shadow:
            0 1px 2px rgba(31, 45, 80, 0.07),
            0 3px 10px rgba(31, 45, 80, 0.07);
        }
      }
    }
  }

  .vendor-filter {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-block-size: 30px;
    padding: 4px 10px 4px 6px;
    border: 1px solid transparent;
    border-radius: 8px;
    background: rgba(255, 255, 255, 0.62);
    color: #55637a;
    font-size: 12px;
    font-weight: 500;
    cursor: pointer;
    transition:
      border-color 0.16s ease,
      background-color 0.16s ease,
      color 0.16s ease,
      box-shadow 0.16s ease;

    &:first-child {
      padding-left: 11px;
    }

    &:hover {
      background: rgba(255, 255, 255, 0.94);
      color: #264a7a;
    }

    &.is-active {
      border-color: rgba(63, 120, 184, 0.3);
      background: #ffffff;
      color: #234d94;
      font-weight: 650;
      box-shadow: 0 2px 8px rgba(31, 45, 80, 0.07);
    }

    &:focus-visible {
      outline: 2px solid #3f78b8;
      outline-offset: 1px;
    }
  }

  .ranking-chart {
    min-height: 620px;
    overflow: hidden;
    border: 1px solid rgba(255, 255, 255, 0.85);
    border-radius: 16px;
    background: rgba(255, 255, 255, 0.8);
    box-shadow:
      0 8px 28px rgba(31, 45, 80, 0.055),
      inset 0 1px 0 rgba(255, 255, 255, 0.92);

    &__content {
      padding: 18px 24px 16px;
    }

    &__skeleton {
      display: flex;
      flex-direction: column;
      gap: 18px;
      padding: 28px 24px;
    }

    &__error {
      min-height: 420px;
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 12px;
      color: #7d8799;
      font-size: 13px;
    }
  }

  .skeleton-row {
    display: grid;
    grid-template-columns: 36px 280px minmax(0, 1fr);
    align-items: center;
    gap: 18px;

    span {
      height: 14px;
      border-radius: 6px;
      background: linear-gradient(90deg, #edf0f4 25%, #f7f8fa 50%, #edf0f4 75%);
      background-size: 200% 100%;
      animation: skeleton-shimmer 1.4s infinite linear;

      &:first-child {
        height: 34px;
      }

      &:last-child {
        height: 28px;
      }
    }
  }

  .chart-legend {
    display: flex;
    min-height: 24px;
    align-items: center;
    justify-content: flex-end;
    gap: 16px;
    margin-bottom: 4px;
    color: #6b768a;
    font-size: 12px;

    span {
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }

    i {
      width: 10px;
      height: 10px;
      border-radius: 3px;

      &.is-primary {
        background: linear-gradient(135deg, #3e74c8, #6492e8);
      }

      &.is-secondary {
        background: #23a181;
      }
    }
  }

  .chart-head,
  .chart-row {
    display: grid;
    grid-template-columns: 48px 320px minmax(260px, 1fr);
    align-items: center;
    gap: 16px;
  }

  .chart-head {
    min-height: 36px;
    padding-bottom: 8px;
    color: #8590a3;
    font-size: 11.5px;
    font-weight: 600;

    &__rank {
      text-align: center;
    }
  }

  .chart-axis {
    display: flex;
    justify-content: space-between;
    padding-right: 1px;
    font-variant-numeric: tabular-nums;
  }

  .chart-rows {
    border-top: 1px solid rgba(15, 23, 42, 0.07);
  }

  .chart-row {
    min-height: 64px;
    padding: 10px 8px;
    margin: 0 -8px;
    border-radius: 10px;
    border-bottom: 1px solid rgba(15, 23, 42, 0.055);
    transition: background-color 0.16s ease;

    &:hover {
      background: rgba(240, 245, 253, 0.72);
    }

    &:last-child {
      border-bottom: 0;
    }

    &__rank {
      display: inline-flex;
      width: 34px;
      height: 34px;
      align-items: center;
      justify-content: center;
      justify-self: center;
      border-radius: 10px;
      color: #6b778c;
      background: rgba(105, 119, 143, 0.09);
      font-size: 12.5px;
      font-weight: 750;
      font-variant-numeric: tabular-nums;

      &.is-rank-1 {
        color: #ffffff;
        background: linear-gradient(135deg, #f59e0b 0%, #d97706 100%);
        box-shadow: 0 3px 10px rgba(217, 119, 6, 0.3);
      }

      &.is-rank-2 {
        color: #ffffff;
        background: linear-gradient(135deg, #64748b 0%, #475569 100%);
        box-shadow: 0 3px 10px rgba(71, 85, 105, 0.25);
      }

      &.is-rank-3 {
        color: #ffffff;
        background: linear-gradient(135deg, #c68652 0%, #a16236 100%);
        box-shadow: 0 3px 10px rgba(161, 98, 54, 0.26);
      }
    }

    &__identity {
      display: flex;
      align-items: center;
      gap: 12px;
      min-width: 0;
    }

    &__identity-text {
      min-width: 0;

      strong {
        display: block;
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
        color: #162033;
        font-size: 13.5px;
        font-weight: 700;
        letter-spacing: -0.01em;
      }
    }

    &__org-line {
      display: flex;
      align-items: center;
      gap: 6px;
      margin-top: 3px;
      min-width: 0;
    }

    &__org-pill {
      flex: 0 0 auto;
      padding: 1px 6px;
      border-radius: 5px;
      color: var(--brand-color);
      background: var(--brand-soft);
      font-size: 10.5px;
      font-weight: 650;
      line-height: 1.45;
    }

    &__agent {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      color: #848fa4;
      font-size: 11px;
    }

    &__plot {
      position: relative;
      height: 32px;
      border-left: 1px solid rgba(15, 23, 42, 0.08);
      background-image: linear-gradient(to right, rgba(31, 45, 68, 0.06) 1px, transparent 1px);
      background-size: var(--grid-size) 100%;

      &.is-dual {
        display: flex;
        flex-direction: column;
        justify-content: center;
        gap: 5px;

        .chart-row__metric {
          height: 12px;
        }
      }
    }

    &__metric {
      position: relative;
      height: 100%;
    }

    &__bar {
      width: var(--bar-width);
      height: 100%;
      border-radius: 0 6px 6px 0;
      background: linear-gradient(90deg, var(--bar-color) 0%, var(--bar-end) 100%);
      box-shadow: 0 3px 10px color-mix(in srgb, var(--bar-color) 24%, transparent);
      transform: scaleX(0);
      transform-origin: left center;
      animation: bar-grow 0.6s cubic-bezier(0.22, 1, 0.36, 1) var(--bar-delay) forwards;

      &.is-secondary {
        width: var(--secondary-width);
        background: linear-gradient(90deg, #1ea381 0%, #3ec39f 100%);
        box-shadow: 0 3px 10px rgba(30, 163, 129, 0.22);
        animation-delay: calc(var(--bar-delay) + 45ms);
      }
    }

    &__score {
      position: absolute;
      top: 50%;
      left: min(calc(var(--bar-width) + 9px), calc(100% - 46px));
      color: #2f3e57;
      font-size: 12px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
      transform: translateY(-50%);

      &.is-secondary {
        left: min(calc(var(--secondary-width) + 9px), calc(100% - 46px));
        color: #1c8569;
      }
    }

    &__mobile-scores {
      display: none;
    }
  }

  @keyframes bar-grow {
    to {
      transform: scaleX(1);
    }
  }

  @keyframes skeleton-shimmer {
    from {
      background-position: 200% 0;
    }
    to {
      background-position: -200% 0;
    }
  }

  @media (max-width: 960px) {
    .chart-head,
    .chart-row {
      grid-template-columns: 44px 250px minmax(200px, 1fr);
      gap: 12px;
    }
  }

  @media (max-width: 720px) {
    .ranking-page {
      &__benchmarks {
        display: flex;
        width: 100%;

        a {
          min-width: 0;
          flex: 1;
          padding: 8px 6px;
          font-size: 11.5px;
        }
      }
    }

    .ranking-chart {
      min-height: 0;

      &__content {
        padding: 10px 12px;
      }

      &__error {
        min-height: 300px;
      }
    }

    .chart-head {
      display: none;
    }

    .chart-row {
      grid-template-columns: 34px minmax(0, 1fr) auto;
      gap: 10px;
      min-height: 76px;
      padding: 10px 4px;
      margin: 0 -4px;

      &__rank {
        width: 30px;
        height: 30px;
      }

      &__mobile-scores {
        display: grid;
        justify-items: end;
        gap: 2px;
        color: #3a4a63;
        font-size: 12px;
        font-variant-numeric: tabular-nums;

        strong.is-secondary {
          color: #1c8569;
        }
      }

      &__plot {
        grid-column: 2 / -1;
        height: 9px;
        margin-top: -2px;
        border-left: 0;
        border-radius: 5px;
        background-color: rgba(64, 79, 105, 0.07);
        background-image: none;

        &.is-dual {
          height: 20px;
          gap: 4px;

          .chart-row__metric {
            height: 8px;
          }
        }
      }

      &__bar {
        border-radius: 5px;
        box-shadow: none;
      }

      &__score {
        display: none;
      }
    }

    .skeleton-row {
      grid-template-columns: 30px minmax(0, 1fr);

      span:last-child {
        grid-column: 2;
        height: 8px;
      }
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .chart-row__bar,
    .skeleton-row span {
      animation-duration: 0.01ms;
      animation-delay: 0ms;
    }

    .ranking-page__benchmarks a,
    .vendor-filter,
    .chart-row {
      transition-duration: 0.01ms;
    }
  }
</style>
