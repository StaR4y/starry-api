<script setup lang="ts">
  import { t } from '@/i18n';
  import { computed, onMounted, ref, watch, type CSSProperties } from 'vue';
  import { Search } from '@element-plus/icons-vue';
  import ProviderLogo from '@/components/ProviderLogo.vue';
  import { systemApi } from '@/api';
  import type {
    ModelRadarDimensionMeta,
    ModelRadarDimensionScore,
    ModelRadarModelEntry,
    ModelRadarSnapshot,
  } from '@/types/api';
  import { getProviderTheme } from '@/utils/providerBrand';
  import { withRadarPricing } from '@/utils/radarPricingFallback';
  import { webHost, webLink } from '@/utils/webLink';

  const COMPARE_AVERAGE = '__cohort_average__';
  type SortMode = 'eci' | 'value' | 'price';

  const snapshot = ref<ModelRadarSnapshot | null>(null);
  const loading = ref(true);
  const error = ref('');
  const searchQuery = ref('');
  const sortMode = ref<SortMode>('eci');
  const selectedModelId = ref('');
  const compareTargetId = ref(COMPARE_AVERAGE);
  const hoveredDimKey = ref<string | null>(null);
  const expandedDimKey = ref<string | null>(null);

  const dimensionLabelMap: Record<string, () => string> = {
    coding: () => t('编程能力'),
    reasoning: () => t('科研推理'),
    professional: () => t('专业办公'),
    knowledge: () => t('知识问答'),
    value: () => t('性价比'),
    price: () => t('价格优势'),
    math: () => t('数学推演'),
    hard_prompts: () => t('高难推理'),
    instruction_following: () => t('指令遵循'),
    creative_writing: () => t('创意写作'),
    chinese: () => t('中文能力'),
    science: () => t('科学专研'),
    agentic: () => t('智能体实战'),
  };

  function dimensionLabel(meta: ModelRadarDimensionMeta) {
    return dimensionLabelMap[meta.key]?.() ?? meta.label;
  }

  function accessibilityBadge(value: string) {
    const normalized = value.toLowerCase();
    if (normalized.includes('open')) return { label: t('开源权重'), tone: 'open' as const };
    if (normalized.includes('closed')) return { label: t('闭源'), tone: 'closed' as const };
    return { label: t('受限预览'), tone: 'other' as const };
  }

  async function loadRadar() {
    loading.value = true;
    error.value = '';
    try {
      const payload = await systemApi.modelRankingRadar();
      if (!Array.isArray(payload.models) || payload.models.length === 0) {
        throw new Error('INVALID_RADAR_DATA');
      }
      const models = withRadarPricing(payload.models);
      snapshot.value = { ...payload, models };
      const preferred =
        models.find((m) => m.testedDimensions === 6 && m.priceIndex != null) ??
        models.find((m) => m.testedDimensions === 6) ??
        models[0];
      selectedModelId.value = preferred.id;
    } catch {
      error.value = t('六维图数据暂时无法载入');
    } finally {
      loading.value = false;
    }
  }

  const sortedModels = computed(() => {
    const models = [...(snapshot.value?.models ?? [])];
    if (sortMode.value === 'value') {
      models.sort((a, b) => {
        const av = a.valueIndex ?? -1;
        const bv = b.valueIndex ?? -1;
        if (bv !== av) return bv - av;
        return b.eci - a.eci;
      });
    } else if (sortMode.value === 'price') {
      models.sort((a, b) => {
        const ap = a.priceIndex ?? -1;
        const bp = b.priceIndex ?? -1;
        if (bp !== ap) return bp - ap;
        return b.eci - a.eci;
      });
    } else {
      models.sort((a, b) => a.rank - b.rank);
    }
    const q = searchQuery.value.trim().toLowerCase();
    if (!q) return models;
    return models.filter(
      (m) => m.model.toLowerCase().includes(q) || m.organization.toLowerCase().includes(q),
    );
  });

  const selectedModel = computed<ModelRadarModelEntry | null>(() => {
    const models = snapshot.value?.models ?? [];
    return models.find((m) => m.id === selectedModelId.value) ?? models[0] ?? null;
  });

  const compareModel = computed<ModelRadarModelEntry | null>(() => {
    if (compareTargetId.value === COMPARE_AVERAGE) return null;
    return snapshot.value?.models.find((m) => m.id === compareTargetId.value) ?? null;
  });

  const activeTheme = computed(() =>
    getProviderTheme(selectedModel.value?.organization || selectedModel.value?.model),
  );

  const compareColor = computed(() => {
    if (!compareModel.value) return '#e06356';
    const cmpTheme = getProviderTheme(compareModel.value.organization || compareModel.value.model);
    if (cmpTheme.brand === activeTheme.value.brand) {
      return activeTheme.value.brand === 'anthropic' ? '#3b82f6' : '#e06356';
    }
    return cmpTheme.color;
  });

  const stageThemeVars = computed<CSSProperties & Record<`--${string}`, string>>(() => ({
    '--active-brand': activeTheme.value.color,
    '--active-brand-end': activeTheme.value.secondary,
    '--active-brand-soft': activeTheme.value.softBg,
    '--active-brand-border': activeTheme.value.border,
    '--compare-color': compareColor.value,
  }));

  const comparisonLabel = computed(() =>
    compareModel.value ? compareModel.value.model : t('本轮模型平均值'),
  );

  const compareOptions = computed(() =>
    (snapshot.value?.models ?? []).filter((m) => m.id !== selectedModel.value?.id),
  );

  watch(selectedModelId, (nextId) => {
    if (compareTargetId.value === nextId) {
      compareTargetId.value = COMPARE_AVERAGE;
    }
    expandedDimKey.value = null;
  });

  const totalModels = computed(() => snapshot.value?.models.length ?? 0);
  const isEloScale = computed(() => (selectedModel.value?.eci ?? 0) > 200);
  const isAihotSource = computed(
    () =>
      Boolean(snapshot.value?.sourceUrl?.includes('aihot.news')) ||
      Boolean(snapshot.value?.title.includes('AIHOT')),
  );
  const primaryScoreLabel = computed(() => {
    if (isAihotSource.value) return t('AIHOT 评分');
    if (isEloScale.value) return 'Arena Elo';
    return t('综合 ECI');
  });
  const pricedCount = computed(
    () => (snapshot.value?.models ?? []).filter((m) => m.priceIndex != null).length,
  );
  const sourceLink = computed(() => webLink(snapshot.value?.sourceUrl));

  const criteriaItems = computed(() => {
    const c = snapshot.value?.criteria;
    if (!c) return [];
    const items: string[] = [];
    if (c.maxAgeDays > 0) {
      const base = t('近 {p0} 天发布', { p0: c.maxAgeDays });
      items.push(c.minReleaseDate ? `${base} (≥ ${c.minReleaseDate.replace(/-/g, '.')})` : base);
    }
    if (c.minElo > 0) {
      items.push(
        isEloScale.value
          ? `Arena Elo ≥ ${c.minElo}`
          : t('AIHOT 评分 ≥ {p0}', { p0: c.minElo }),
      );
    }
    if (c.minDimensionElo > 0) {
      items.push(t('单维 ≥ {p0}', { p0: c.minDimensionElo }));
    }
    if (c.minVotes > 0) {
      items.push(
        isEloScale.value
          ? t('≥ {p0} 次盲测', { p0: c.minVotes.toLocaleString() })
          : t('≥ {p0} 项评测', { p0: c.minVotes }),
      );
    }
    if (c.requireFullDimensions) {
      items.push(t('6/6 维完整'));
    }
    return items;
  });

  function formatYearMonth(date: string | null | undefined) {
    if (!date) return '';
    return date.slice(0, 7).replace(/-/g, '.');
  }

  const cohortSixDimAverage = computed(() => {
    const dims = snapshot.value?.dimensions ?? [];
    if (!dims.length) return 0;
    const pool = isAihotSource.value
      ? dims.filter((d) => d.key !== 'value' && d.key !== 'price')
      : dims;
    if (!pool.length) return 0;
    return Math.round((pool.reduce((acc, d) => acc + d.cohortAverage, 0) / pool.length) * 10) / 10;
  });

  const comparisonMean = computed(() =>
    compareModel.value?.sixDimAverage != null
      ? compareModel.value.sixDimAverage
      : cohortSixDimAverage.value,
  );

  const meanDelta = computed(() => {
    const current = selectedModel.value?.sixDimAverage;
    if (current == null) return null;
    return Math.round((current - comparisonMean.value) * 10) / 10;
  });

  // 放大版六维雷达图几何（640 × 486，中心 (320, 242)，半径 176，视觉舒展大气）
  const CX = 320;
  const CY = 242;
  const RADIUS = 176;
  const GRID_RING_RATIOS = [0.34, 0.56, 0.78, 1.0];

  const dimBounds = computed(() => {
    const map = new Map<string, { min: number; max: number; avg: number }>();
    const models = snapshot.value?.models ?? [];
    for (const meta of snapshot.value?.dimensions ?? []) {
      const vals: number[] = [];
      for (const m of models) {
        const d = m.dimensions.find((x) => x.key === meta.key);
        if (d?.score != null) vals.push(d.score);
      }
      const min = vals.length ? Math.min(...vals) : 0;
      const max = vals.length ? Math.max(...vals) : 100;
      map.set(meta.key, { min, max, avg: meta.cohortAverage });
    }
    return map;
  });

  function normalizedRatio(dimKey: string, value: number) {
    if (isEloScale.value) {
      // 以各维度本轮均值为 0.56 基准半径、±78 Elo 铺满 [0.16, 0.98]，消除跨分类 Elo 基准偏移并突出长短板
      const avg = dimBounds.value.get(dimKey)?.avg ?? 1500;
      return Math.max(0.16, Math.min(0.98, 0.56 + ((value - avg) / 78) * 0.42));
    }
    const clamped = Math.max(20, Math.min(99, value));
    return 0.14 + ((clamped - 20) / 79) * 0.84;
  }

  function vertexPointByRatio(index: number, ratio: number) {
    const angle = (-90 + index * 60) * (Math.PI / 180);
    const r = ratio * RADIUS;
    return {
      x: CX + r * Math.cos(angle),
      y: CY + r * Math.sin(angle),
    };
  }

  function hexPointsByRatio(ratio: number) {
    return Array.from({ length: 6 }, (_, i) => {
      const p = vertexPointByRatio(i, ratio);
      return `${p.x.toFixed(1)},${p.y.toFixed(1)}`;
    }).join(' ');
  }

  interface AxisViewModel {
    index: number;
    key: string;
    label: string;
    score: number | null;
    rank: number | null;
    scoredCount: number;
    compareScore: number | null;
    delta: number | null;
    benchmarks: ModelRadarDimensionScore['benchmarks'];
    outer: { x: number; y: number };
    point: { x: number; y: number } | null;
    comparePoint: { x: number; y: number } | null;
    layout: {
      anchor: 'middle' | 'start' | 'end';
      x: number;
      titleY: number;
      scoreY: number;
    };
  }

  const axisData = computed<AxisViewModel[]>(() => {
    const dims = snapshot.value?.dimensions ?? [];
    const model = selectedModel.value;
    if (!dims.length || !model) return [];

    const byKey = new Map(model.dimensions.map((d) => [d.key, d]));
    const compareByKey = compareModel.value
      ? new Map(compareModel.value.dimensions.map((d) => [d.key, d]))
      : null;

    const layouts: AxisViewModel['layout'][] = [
      { anchor: 'middle', x: CX, titleY: 24, scoreY: 46 },
      { anchor: 'start', x: 492, titleY: 148, scoreY: 170 },
      { anchor: 'start', x: 492, titleY: 320, scoreY: 342 },
      { anchor: 'middle', x: CX, titleY: 446, scoreY: 468 },
      { anchor: 'end', x: 148, titleY: 320, scoreY: 342 },
      { anchor: 'end', x: 148, titleY: 148, scoreY: 170 },
    ];

    return dims.slice(0, 6).map((meta, index) => {
      const dim = byKey.get(meta.key);
      const score = dim?.score ?? null;
      const compareScore = compareByKey
        ? (compareByKey.get(meta.key)?.score ?? null)
        : meta.cohortAverage;
      const delta =
        score != null && compareScore != null
          ? Math.round((score - compareScore) * 10) / 10
          : null;
      return {
        index,
        key: meta.key,
        label: dimensionLabel(meta),
        score,
        rank: dim?.rank ?? null,
        scoredCount: dim?.scoredCount ?? meta.scoredCount,
        compareScore,
        delta,
        benchmarks: dim?.benchmarks ?? [],
        outer: vertexPointByRatio(index, 1.0),
        point: score != null ? vertexPointByRatio(index, normalizedRatio(meta.key, score)) : null,
        comparePoint:
          compareScore != null
            ? vertexPointByRatio(index, normalizedRatio(meta.key, compareScore))
            : null,
        layout: layouts[index],
      };
    });
  });

  const modelPolygonPoints = computed(() => {
    const tested = axisData.value.filter((a) => a.point != null);
    if (tested.length < 3) return '';
    return tested.map((a) => `${a.point!.x.toFixed(1)},${a.point!.y.toFixed(1)}`).join(' ');
  });

  const comparePolygonPoints = computed(() => {
    const tested = axisData.value.filter((a) => a.comparePoint != null);
    if (tested.length < 3) return '';
    return tested
      .map((a) => `${a.comparePoint!.x.toFixed(1)},${a.comparePoint!.y.toFixed(1)}`)
      .join(' ');
  });

  const isPartialModel = computed(() => (selectedModel.value?.testedDimensions ?? 6) < 6);
  const highlightedKey = computed(() => hoveredDimKey.value ?? expandedDimKey.value);

  const radarSummary = computed(() => {
    if (!selectedModel.value) return '';
    const parts = axisData.value.map(
      (a) => `${a.label} ${a.score != null ? a.score.toFixed(1) : t('待测')}`,
    );
    return `${selectedModel.value.model} (${selectedModel.value.organization}) ECI ${selectedModel.value.eci.toFixed(2)} · ${parts.join(' / ')}`;
  });

  function toggleDimension(key: string) {
    expandedDimKey.value = expandedDimKey.value === key ? null : key;
  }

  function barPct(dimKey: string, score: number | null) {
    if (score == null) return 0;
    if (isEloScale.value) {
      return Math.round(normalizedRatio(dimKey, score) * 100);
    }
    return Math.round(Math.max(4, Math.min(100, score)));
  }

  function formatMetricScore(score: number) {
    return isEloScale.value ? Math.round(score).toString() : score.toFixed(1);
  }

  function formatBenchVal(bench: { name: string; score: number }) {
    if (bench.name === '盲测票数') return Math.round(bench.score).toLocaleString();
    if (bench.name === '实测项数') return `${Math.round(bench.score)} ${t('项')}`;
    if (bench.name === '领域覆盖率') return `${Math.round(bench.score)}%`;
    if (bench.name.includes('$/M')) return `${formatUsd(bench.score)}/M`;
    if (bench.name.includes('AIHOT') || bench.name.includes('性价比')) {
      return bench.score.toFixed(1);
    }
    if (bench.name.includes('CI')) return `±${bench.score.toFixed(1)}`;
    if (isEloScale.value || bench.score > 200) return `${Math.round(bench.score)} Elo`;
    return `${bench.score.toFixed(1)}%`;
  }

  function formatDetailHint(axis: AxisViewModel) {
    if (!axis.benchmarks.length) return t('待测');
    if (isAihotSource.value) {
      const items = axis.benchmarks.find((b) => b.name === '实测项数');
      const cov = axis.benchmarks.find((b) => b.name === '领域覆盖率');
      const blended = axis.benchmarks.find((b) => b.name === '综合单价 ($/M)');
      if (items || cov) {
        const parts: string[] = [];
        if (items) parts.push(`${Math.round(items.score)} ${t('项评测')}`);
        if (cov) parts.push(`${t('覆盖')} ${Math.round(cov.score)}%`);
        return parts.join(' · ');
      }
      if (blended) {
        return `${t('综合单价')} ${formatUsd(blended.score)}/M`;
      }
      return axis.benchmarks[0].score.toFixed(1);
    }
    if (isEloScale.value) {
      const ci = axis.benchmarks.find((b) => b.name.includes('CI'));
      const votes = axis.benchmarks.find((b) => b.name === '盲测票数');
      const parts: string[] = [];
      if (ci) parts.push(`±${ci.score.toFixed(1)}`);
      if (votes) parts.push(`${Math.round(votes.score).toLocaleString()} ${t('盲测票数')}`);
      return parts.join(' · ') || `${Math.round(axis.benchmarks[0].score)} Elo`;
    }
    return `${compactBenchmarkName(axis.benchmarks[0].name)} ${axis.benchmarks[0].score.toFixed(1)}%`;
  }

  function formatDelta(delta: number | null) {
    if (delta == null) return '';
    return `${delta >= 0 ? '+' : ''}${delta.toFixed(1)}`;
  }

  function formatUsd(price: number | null | undefined) {
    if (price == null) return '—';
    return price < 1 ? `$${price.toFixed(2)}` : `$${price % 1 === 0 ? price.toFixed(0) : price.toFixed(2)}`;
  }

  function listScoreLabel(item: ModelRadarModelEntry) {
    if (sortMode.value === 'value') {
      return item.valueIndex != null ? item.valueIndex.toFixed(1) : '—';
    }
    if (sortMode.value === 'price') {
      return item.blendedPricePerMTok != null ? `${formatUsd(item.blendedPricePerMTok)}/M` : '—';
    }
    return item.eci.toFixed(1);
  }

  function listRankNumber(item: ModelRadarModelEntry, idx: number) {
    if (sortMode.value === 'value') return item.valueRank ?? idx + 1;
    if (sortMode.value === 'price') return item.priceRank ?? idx + 1;
    return item.rank;
  }

  function rowStyle(item: ModelRadarModelEntry): CSSProperties & Record<`--${string}`, string> {
    const theme = getProviderTheme(item.organization || item.model);
    return {
      '--row-brand': theme.color,
      '--row-brand-soft': theme.softBg,
    };
  }

  function compactBenchmarkName(name: string) {
    return name
      .replace(/-v2-Private$/i, '')
      .replace(/-Private$/i, '')
      .replace(/^OTIS Mock AIME 2024-2025$/i, 'OTIS AIME')
      .replace(/^FrontierMath-Tiers-1-3$/i, 'FrontierMath T1-3')
      .replace(/^FrontierMath-Tier-4$/i, 'FrontierMath T4');
  }

  onMounted(loadRadar);
</script>

<template>
  <div class="radar-workspace" :style="stageThemeVars">
    <div
      v-if="loading && !snapshot"
      class="radar-workspace__loading"
      :aria-label="t('正在载入六维图')"
    >
      <el-skeleton :rows="10" animated />
    </div>

    <div v-else-if="error && !snapshot" class="radar-workspace__error">
      <span>{{ error }}</span>
      <el-button text @click="loadRadar">{{ t('重试') }}</el-button>
    </div>

    <div v-else-if="snapshot && selectedModel" class="radar-shell">
      <div v-if="criteriaItems.length > 0" class="criteria-bar">
        <div class="criteria-bar__rules">
          <span class="criteria-bar__tag">{{ t('上榜前提') }}</span>
          <ul class="criteria-bar__list" role="list">
            <li v-for="rule in criteriaItems" :key="rule">{{ rule }}</li>
          </ul>
        </div>
        <span
          v-if="snapshot.criteria && snapshot.criteria.candidateCount > 0"
          class="criteria-bar__count"
        >
          {{
            t('{p0} 款入榜 / {p1} 款候选', {
              p0: snapshot.criteria.qualifiedCount,
              p1: snapshot.criteria.candidateCount,
            })
          }}
        </span>
      </div>

      <div class="radar-layout">
        <!-- 左侧：竖排模型榜单（支持按 ECI / 性价比 / 价格 排序） -->
        <aside class="model-rail" :aria-label="t('模型筛选列表')">
          <div class="model-rail__top">
            <el-input
              v-model="searchQuery"
              clearable
              size="small"
              :prefix-icon="Search"
              :placeholder="t('搜索模型或厂商')"
            />

            <div class="sort-tabs" role="tablist" :aria-label="t('排序方式')">
              <button
                type="button"
                role="tab"
                class="sort-tab"
                :class="{ 'is-active': sortMode === 'eci' }"
                :aria-selected="sortMode === 'eci'"
                @click="sortMode = 'eci'"
              >
                {{ primaryScoreLabel }}
              </button>
              <button
                type="button"
                role="tab"
                class="sort-tab"
                :class="{ 'is-active': sortMode === 'value' }"
                :aria-selected="sortMode === 'value'"
                @click="sortMode = 'value'"
              >
                {{ t('性价比') }}
              </button>
              <button
                type="button"
                role="tab"
                class="sort-tab"
                :class="{ 'is-active': sortMode === 'price' }"
                :aria-selected="sortMode === 'price'"
                @click="sortMode = 'price'"
              >
                {{ t('价格') }}
              </button>
            </div>
          </div>

          <div class="model-rail__list" role="list">
            <button
              v-for="(item, idx) in sortedModels"
              :key="item.id"
              type="button"
              class="rail-row"
              :class="{ 'is-active': item.id === selectedModel.id }"
              :style="rowStyle(item)"
              :aria-pressed="item.id === selectedModel.id"
              @click="selectedModelId = item.id"
            >
              <span
                class="rail-row__rank"
                :class="`is-top-${Math.min(listRankNumber(item, idx), 4)}`"
              >
                {{ String(listRankNumber(item, idx)).padStart(2, '0') }}
              </span>
              <ProviderLogo
                :provider="item.organization || item.model"
                :size="34"
                variant="vivid"
              />
              <span class="rail-row__info">
                <strong>{{ item.model }}</strong>
                <small>
                  {{ item.organization }}
                  <template v-if="item.releaseDate"> · {{ formatYearMonth(item.releaseDate) }}</template>
                </small>
              </span>
              <span class="rail-row__metric">{{ listScoreLabel(item) }}</span>
            </button>

            <p v-if="sortedModels.length === 0" class="model-rail__empty">
              {{ t('未找到匹配模型') }}
            </p>
          </div>
        </aside>

        <!-- 右侧：无边框竖向主舞台（模型头 -> 4 项核心指数 -> 放大六维图 -> 无边框竖向能力明细） -->
        <article class="radar-canvas">
          <header class="hero-head">
            <div class="hero-head__brand">
              <ProviderLogo
                :provider="selectedModel.organization || selectedModel.model"
                :size="54"
                variant="vivid"
              />
              <div class="hero-head__titles">
                <div class="hero-head__name-row">
                  <h2>{{ selectedModel.model }}</h2>
                  <span
                    class="access-pill"
                    :class="`is-${accessibilityBadge(selectedModel.accessibility).tone}`"
                  >
                    {{ accessibilityBadge(selectedModel.accessibility).label }}
                  </span>
                </div>
                <p>
                  {{ selectedModel.organization }}
                  <template v-if="selectedModel.releaseDate">
                    · {{ t('{p0} 发布', { p0: selectedModel.releaseDate.replace(/-/g, '.') }) }}
                  </template>
                  ·
                  {{
                    isEloScale
                      ? t('{p0} 次盲测', { p0: selectedModel.benchmarkCount.toLocaleString() })
                      : t('{p0} 项基准', { p0: selectedModel.benchmarkCount })
                  }}
                </p>
              </div>
            </div>

            <div class="hero-head__compare">
              <el-select
                v-model="compareTargetId"
                filterable
                size="small"
                class="compare-select"
                :aria-label="t('对比基准')"
              >
                <template #prefix>
                  <span class="vs-tag">VS</span>
                </template>
                <el-option :label="t('本轮模型平均值')" :value="COMPARE_AVERAGE" />
                <el-option
                  v-for="other in compareOptions"
                  :key="other.id"
                  :label="`#${other.rank} ${other.model}`"
                  :value="other.id"
                />
              </el-select>
            </div>
          </header>

          <!-- 无边框四项核心指数条：AIHOT 评分、能力均分、性价比指数、价格指数 -->
          <dl class="index-strip">
            <div class="index-item">
              <dt>{{ primaryScoreLabel }}</dt>
              <dd>
                <strong>{{ isEloScale || isAihotSource ? selectedModel.eci.toFixed(1) : selectedModel.eci.toFixed(2) }}</strong>
                <span class="index-item__rank">#{{ selectedModel.rank }}/{{ totalModels }}</span>
              </dd>
            </div>

            <div class="index-item">
              <dt>{{ isAihotSource ? t('四维能力均分') : t('六维均分') }}</dt>
              <dd>
                <strong>
                  {{
                    selectedModel.sixDimAverage != null
                      ? selectedModel.sixDimAverage.toFixed(1)
                      : '—'
                  }}
                </strong>
                <span
                  v-if="meanDelta != null"
                  class="index-item__delta"
                  :class="meanDelta >= 0 ? 'is-up' : 'is-down'"
                >
                  {{ formatDelta(meanDelta) }}
                </span>
              </dd>
            </div>

            <div class="index-item">
              <dt>{{ t('性价比指数') }}</dt>
              <dd>
                <strong :class="{ 'is-value': selectedModel.valueIndex != null, 'is-na': selectedModel.valueIndex == null }">
                  {{
                    selectedModel.valueIndex != null
                      ? selectedModel.valueIndex.toFixed(1)
                      : t('暂无报价')
                  }}
                </strong>
                <span v-if="selectedModel.valueRank != null" class="index-item__rank">
                  #{{ selectedModel.valueRank }}/{{ pricedCount }}
                </span>
              </dd>
            </div>

            <div class="index-item">
              <dt>{{ t('价格指数') }}</dt>
              <dd>
                <strong :class="{ 'is-na': selectedModel.priceIndex == null }">
                  {{
                    selectedModel.priceIndex != null
                      ? selectedModel.priceIndex.toFixed(1)
                      : t('暂无报价')
                  }}
                </strong>
                <span v-if="selectedModel.blendedPricePerMTok != null" class="index-item__price">
                  {{ formatUsd(selectedModel.blendedPricePerMTok) }}/M
                </span>
              </dd>
              <p
                v-if="selectedModel.inputPricePerMTok != null && selectedModel.outputPricePerMTok != null"
                class="index-item__sub"
              >
                {{
                  t('入 {p0} · 出 {p1}', {
                    p0: formatUsd(selectedModel.inputPricePerMTok),
                    p1: formatUsd(selectedModel.outputPricePerMTok),
                  })
                }}
              </p>
            </div>
          </dl>

          <!-- 放大居中无边框六维雷达图 -->
          <figure class="radar-hero-plot">
            <div class="radar-hero-plot__aura" aria-hidden="true" />

            <svg
              class="radar-svg"
              viewBox="0 0 640 486"
              role="img"
              :aria-label="radarSummary"
            >
              <title>{{ radarSummary }}</title>
              <defs>
                <linearGradient id="brandRadarFillV5" x1="0%" y1="0%" x2="100%" y2="100%">
                  <stop offset="0%" :stop-color="activeTheme.color" stop-opacity="0.34" />
                  <stop offset="100%" :stop-color="activeTheme.secondary" stop-opacity="0.16" />
                </linearGradient>
                <linearGradient id="brandRadarStrokeV5" x1="0%" y1="0%" x2="100%" y2="100%">
                  <stop offset="0%" :stop-color="activeTheme.color" />
                  <stop offset="100%" :stop-color="activeTheme.secondary" />
                </linearGradient>
              </defs>

              <g class="radar-grid">
                <polygon
                  v-for="ratio in GRID_RING_RATIOS"
                  :key="ratio"
                  :points="hexPointsByRatio(ratio)"
                  class="radar-grid__ring"
                  :class="{ 'is-outer': ratio === 1.0 }"
                />
                <line
                  v-for="axis in axisData"
                  :key="`spoke-${axis.key}`"
                  :x1="CX"
                  :y1="CY"
                  :x2="axis.outer.x"
                  :y2="axis.outer.y"
                  class="radar-grid__spoke"
                  :class="{ 'is-active': highlightedKey === axis.key }"
                />
              </g>

              <polygon
                v-if="comparePolygonPoints"
                :points="comparePolygonPoints"
                :stroke="compareColor"
                :fill="compareColor"
                fill-opacity="0.08"
                class="radar-poly radar-poly--compare"
              />

              <polygon
                v-if="modelPolygonPoints"
                :points="modelPolygonPoints"
                fill="url(#brandRadarFillV5)"
                stroke="url(#brandRadarStrokeV5)"
                class="radar-poly radar-poly--model"
                :class="{ 'is-partial': isPartialModel }"
              />

              <circle
                v-for="axis in axisData"
                v-show="axis.comparePoint"
                :key="`cmp-${axis.key}`"
                :cx="axis.comparePoint?.x"
                :cy="axis.comparePoint?.y"
                :stroke="compareColor"
                r="3.8"
                class="radar-dot radar-dot--compare"
              />
              <circle
                v-for="axis in axisData"
                v-show="axis.point"
                :key="`mod-${axis.key}`"
                :cx="axis.point?.x"
                :cy="axis.point?.y"
                :fill="activeTheme.color"
                :r="highlightedKey === axis.key ? 7 : 5.4"
                class="radar-dot radar-dot--model"
                @mouseenter="hoveredDimKey = axis.key"
                @mouseleave="hoveredDimKey = null"
                @click="toggleDimension(axis.key)"
              />

              <g
                v-for="axis in axisData"
                :key="`lbl-${axis.key}`"
                class="radar-vertex"
                :class="{
                  'is-active': highlightedKey === axis.key,
                  'is-missing': axis.score == null,
                }"
                role="button"
                tabindex="0"
                :aria-label="`${axis.label} ${axis.score != null ? axis.score.toFixed(1) : t('待测')}`"
                @mouseenter="hoveredDimKey = axis.key"
                @mouseleave="hoveredDimKey = null"
                @focus="hoveredDimKey = axis.key"
                @blur="hoveredDimKey = null"
                @click="toggleDimension(axis.key)"
                @keydown.enter.prevent="toggleDimension(axis.key)"
                @keydown.space.prevent="toggleDimension(axis.key)"
              >
                <text
                  :x="axis.layout.x"
                  :y="axis.layout.titleY"
                  :text-anchor="axis.layout.anchor"
                  class="radar-vertex__label"
                >
                  <tspan>{{ axis.label }}</tspan>
                  <tspan v-if="axis.rank != null" class="radar-vertex__rank" :fill="activeTheme.color">
                    #{{ axis.rank }}
                  </tspan>
                </text>
                <text
                  :x="axis.layout.x"
                  :y="axis.layout.scoreY"
                  :text-anchor="axis.layout.anchor"
                  class="radar-vertex__score"
                >
                  <tspan class="is-model" :fill="axis.score != null ? activeTheme.color : '#94a3b8'">
                    {{ axis.score != null ? formatMetricScore(axis.score) : t('待测') }}
                  </tspan>
                  <tspan v-if="axis.compareScore != null" class="is-sep"> / </tspan>
                  <tspan v-if="axis.compareScore != null" class="is-compare" :fill="compareColor">
                    {{ formatMetricScore(axis.compareScore) }}
                  </tspan>
                </text>
              </g>
            </svg>

            <figcaption class="radar-legend">
              <span>
                <i class="legend-bar is-model" aria-hidden="true" />
                {{ selectedModel.model }}
              </span>
              <span>
                <i class="legend-bar is-compare" aria-hidden="true" />
                {{ comparisonLabel }}
              </span>
            </figcaption>
          </figure>

          <!-- 底部：完全无边框的竖向六维明细列表（按需点击展开全部基准） -->
          <section class="dim-list" :aria-label="t('六维基准明细')">
            <div
              v-for="axis in axisData"
              :key="axis.key"
              class="dim-entry"
              :class="{
                'is-active': highlightedKey === axis.key,
                'is-expanded': expandedDimKey === axis.key,
              }"
              @mouseenter="hoveredDimKey = axis.key"
              @mouseleave="hoveredDimKey = null"
            >
              <button
                type="button"
                class="dim-entry__row"
                :aria-expanded="expandedDimKey === axis.key"
                @click="toggleDimension(axis.key)"
              >
                <div class="dim-entry__head">
                  <span class="dim-entry__name">{{ axis.label }}</span>
                  <span v-if="axis.rank != null" class="dim-entry__rank">#{{ axis.rank }}</span>
                </div>

                <div class="dim-entry__track" aria-hidden="true">
                  <div
                    v-if="axis.score != null"
                    class="dim-entry__fill"
                    :style="{ width: `${barPct(axis.key, axis.score)}%` }"
                  />
                  <div
                    v-if="axis.compareScore != null"
                    class="dim-entry__marker"
                    :style="{ left: `${barPct(axis.key, axis.compareScore)}%` }"
                  />
                </div>

                <div class="dim-entry__scores">
                  <strong :class="{ 'is-muted': axis.score == null }">
                    {{ axis.score != null ? formatMetricScore(axis.score) : t('待测') }}
                  </strong>
                  <span
                    v-if="axis.delta != null"
                    class="dim-entry__delta"
                    :class="axis.delta >= 0 ? 'is-up' : 'is-down'"
                  >
                    {{ formatDelta(axis.delta) }}
                  </span>
                </div>

                <span class="dim-entry__top-bench">
                  {{ formatDetailHint(axis) }}
                </span>
              </button>

              <div v-if="expandedDimKey === axis.key" class="dim-entry__benchmarks">
                <template v-if="axis.benchmarks.length > 0">
                  <span
                    v-for="bench in axis.benchmarks"
                    :key="bench.name"
                    class="bench-pill"
                  >
                    {{ bench.name === '盲测票数' ? t('盲测票数') : compactBenchmarkName(bench.name) }}
                    <b>{{ formatBenchVal(bench) }}</b>
                  </span>
                </template>
                <span v-else class="dim-entry__empty">
                  {{ t('该模型暂未收录此维度的公开基准成绩') }}
                </span>
              </div>
            </div>
          </section>

          <footer class="canvas-footer">
            <span>{{ t('点击维度展开底层基准') }}</span>
            <span v-if="sourceLink">
              {{ t('数据来源') }}
              <a :href="sourceLink" target="_blank" rel="noreferrer">{{ webHost(sourceLink) }}</a>
            </span>
          </footer>
        </article>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
  .radar-workspace {
    &__loading {
      padding: 28px;
    }

    &__error {
      min-height: 360px;
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 12px;
      color: var(--kp-text-muted);
      font-size: 13px;
    }
  }

  .radar-shell {
    display: flex;
    flex-direction: column;
    gap: 18px;
  }

  .criteria-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px 18px;
    flex-wrap: wrap;
    padding: 0 2px 14px;
    border-bottom: 1px solid rgba(15, 23, 42, 0.08);
    font-size: 12px;
    color: #475569;

    &__rules {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
      min-width: 0;
    }

    &__tag {
      padding: 2px 8px;
      border-radius: 6px;
      background: rgba(37, 99, 235, 0.09);
      color: #1d4ed8;
      font-size: 11.5px;
      font-weight: 700;
      white-space: nowrap;
    }

    &__list {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 6px 14px;
      margin: 0;
      padding: 0;
      list-style: none;

      li {
        position: relative;
        color: #334155;
        font-weight: 550;
        font-variant-numeric: tabular-nums;

        & + li::before {
          content: '·';
          position: absolute;
          left: -9px;
          color: #94a3b8;
        }
      }
    }

    &__count {
      color: #64748b;
      font-size: 11.5px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
      white-space: nowrap;
    }
  }

  .radar-layout {
    display: grid;
    grid-template-columns: 278px minmax(0, 1fr);
    gap: 28px;
    align-items: start;
  }

  /* 左侧竖向排行列表（简洁通透，无厚重边框） */
  .model-rail {
    position: sticky;
    top: 12px;
    display: flex;
    flex-direction: column;
    gap: 10px;
    padding-right: 16px;
    border-right: 1px solid rgba(15, 23, 42, 0.08);

    &__top {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    &__list {
      display: flex;
      flex-direction: column;
      gap: 4px;
      max-height: 760px;
      overflow-y: auto;
      padding-right: 4px;
    }

    &__empty {
      margin: 28px 0;
      text-align: center;
      color: var(--kp-text-muted);
      font-size: 12.5px;
    }
  }

  .sort-tabs {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 3px;
    padding: 3px;
    border-radius: 9px;
    background: rgba(76, 91, 116, 0.07);
  }

  .sort-tab {
    min-block-size: 26px;
    padding: 4px 6px;
    border: 0;
    border-radius: 7px;
    background: transparent;
    color: #64748b;
    font-size: 11.5px;
    font-weight: 600;
    cursor: pointer;
    transition:
      background-color 0.16s ease,
      color 0.16s ease,
      box-shadow 0.16s ease;

    &:hover {
      color: #1e293b;
    }

    &.is-active {
      background: #ffffff;
      color: #1d4ed8;
      box-shadow: 0 1px 4px rgba(31, 45, 80, 0.08);
    }

    &:focus-visible {
      outline: 2px solid var(--active-brand);
      outline-offset: -1px;
    }
  }

  .rail-row {
    position: relative;
    display: grid;
    grid-template-columns: 24px 34px minmax(0, 1fr) auto;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 8px 10px;
    border: 0;
    border-radius: 12px;
    background: transparent;
    text-align: left;
    cursor: pointer;
    transition:
      background-color 0.15s ease,
      box-shadow 0.15s ease;

    &:hover {
      background: rgba(255, 255, 255, 0.65);
    }

    &.is-active {
      background: rgba(255, 255, 255, 0.96);
      box-shadow: 0 4px 14px rgba(31, 45, 80, 0.07);

      &::before {
        content: '';
        position: absolute;
        left: 0;
        top: 10px;
        bottom: 10px;
        width: 3.5px;
        border-radius: 0 3px 3px 0;
        background: var(--row-brand);
      }
    }

    &:focus-visible {
      outline: 2px solid var(--row-brand);
      outline-offset: -2px;
    }

    &__rank {
      font-size: 11.5px;
      font-weight: 700;
      color: #94a3b8;
      font-variant-numeric: tabular-nums;
      text-align: center;

      &.is-top-1 {
        color: #d97706;
      }

      &.is-top-2 {
        color: #475569;
      }

      &.is-top-3 {
        color: #b45309;
      }
    }

    &__info {
      min-width: 0;

      strong,
      small {
        display: block;
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      strong {
        color: #162033;
        font-size: 12.5px;
        font-weight: 650;
      }

      small {
        color: #8490a6;
        font-size: 11px;
      }
    }

    &__metric {
      color: var(--row-brand);
      font-size: 12px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
      white-space: nowrap;
    }
  }

  /* 右侧：无边框竖向全景画布 */
  .radar-canvas {
    container-type: inline-size;
    display: flex;
    flex-direction: column;
    gap: 20px;
    min-width: 0;
    padding: 4px 8px 8px;
  }

  .hero-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    flex-wrap: wrap;
    padding-bottom: 16px;
    border-bottom: 1px solid rgba(15, 23, 42, 0.08);

    &__brand {
      display: flex;
      align-items: center;
      gap: 15px;
      min-width: 0;
    }

    &__titles {
      min-width: 0;

      p {
        margin: 4px 0 0;
        color: #64748b;
        font-size: 13px;
      }
    }

    &__name-row {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;

      h2 {
        margin: 0;
        color: #0f172a;
        font-size: clamp(1.4rem, 1.15rem + 0.85vw, 1.85rem);
        font-weight: 800;
        line-height: 1.15;
        letter-spacing: -0.025em;
      }
    }
  }

  .access-pill {
    padding: 2px 9px;
    border-radius: 6px;
    font-size: 11.5px;
    font-weight: 650;

    &.is-closed {
      color: #be4b45;
      background: rgba(224, 99, 86, 0.11);
    }

    &.is-open {
      color: #15803d;
      background: rgba(34, 197, 94, 0.12);
    }

    &.is-other {
      color: #475569;
      background: rgba(100, 116, 139, 0.12);
    }
  }

  .compare-select {
    width: 210px;
  }

  .vs-tag {
    color: var(--compare-color);
    font-size: 10.5px;
    font-weight: 800;
    letter-spacing: 0.06em;
  }

  /* 无边框四项核心指数条 */
  .index-strip {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    margin: 0;
    padding-bottom: 18px;
    border-bottom: 1px solid rgba(15, 23, 42, 0.08);
  }

  .index-item {
    padding: 0 18px;

    &:first-child {
      padding-left: 0;
    }

    & + & {
      border-left: 1px solid rgba(15, 23, 42, 0.08);
    }

    dt {
      color: #7c879d;
      font-size: 12px;
      font-weight: 550;
      margin-bottom: 4px;
    }

    dd {
      margin: 0;
      display: flex;
      align-items: baseline;
      gap: 8px;
      flex-wrap: wrap;
      font-variant-numeric: tabular-nums;

      strong {
        color: #0f172a;
        font-size: 26px;
        font-weight: 800;
        line-height: 1.05;
        letter-spacing: -0.02em;

        &.is-value {
          color: #15803d;
        }

        &.is-na {
          color: #94a3b8;
          font-size: 16px;
          font-weight: 600;
        }
      }
    }

    &__rank {
      color: var(--active-brand);
      font-size: 12.5px;
      font-weight: 700;
    }

    &__price {
      color: #475569;
      font-size: 13px;
      font-weight: 700;
    }

    &__delta {
      font-size: 13px;
      font-weight: 700;

      &.is-up {
        color: #16a34a;
      }

      &.is-down {
        color: #dc2626;
      }
    }

    &__sub {
      margin: 4px 0 0;
      color: #94a3b8;
      font-size: 11px;
      font-variant-numeric: tabular-nums;
    }
  }

  /* 放大无边框居中六维雷达 */
  .radar-hero-plot {
    position: relative;
    margin: 0;
    padding: 8px 0 4px;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 10px;

    &__aura {
      position: absolute;
      inset: 0;
      pointer-events: none;
      background: radial-gradient(
        circle at 50% 48%,
        color-mix(in srgb, var(--active-brand) 14%, transparent) 0%,
        transparent 52%
      );
      transition: background 0.35s ease;
    }
  }

  .radar-svg {
    position: relative;
    z-index: 1;
    display: block;
    width: 100%;
    max-width: 680px;
    height: auto;
    user-select: none;
  }

  .radar-grid {
    &__ring {
      fill: none;
      stroke: rgba(100, 116, 148, 0.16);
      stroke-width: 1.1;

      &.is-outer {
        stroke: rgba(100, 116, 148, 0.28);
      }
    }

    &__spoke {
      stroke: rgba(100, 116, 148, 0.14);
      stroke-width: 1.1;
      transition: stroke 0.16s ease;

      &.is-active {
        stroke: var(--active-brand);
        stroke-opacity: 0.6;
        stroke-width: 1.8;
      }
    }
  }

  .radar-poly {
    transition: all 0.28s ease;

    &--compare {
      stroke-width: 2;
      stroke-dasharray: 6 4;
      stroke-linejoin: round;
    }

    &--model {
      stroke-width: 2.8;
      stroke-linejoin: round;

      &.is-partial {
        stroke-dasharray: 6 3;
      }
    }
  }

  .radar-dot {
    &--compare {
      fill: #ffffff;
      stroke-width: 1.8;
    }

    &--model {
      stroke: #ffffff;
      stroke-width: 2.4;
      cursor: pointer;
      transition: r 0.16s ease;
    }
  }

  .radar-vertex {
    cursor: pointer;

    &:focus-visible {
      outline: 2px solid var(--active-brand);
      outline-offset: 4px;
    }

    &__label {
      fill: #1e293b;
      font-size: 14.5px;
      font-weight: 750;
      transition: fill 0.16s ease;
    }

    &__rank {
      font-size: 12px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
    }

    &__score {
      font-size: 13.5px;
      font-weight: 750;
      font-variant-numeric: tabular-nums;

      .is-sep {
        fill: #cbd5e1;
        font-weight: 400;
      }

      .is-compare {
        font-size: 12.5px;
        font-weight: 600;
      }
    }

    &.is-active .radar-vertex__label {
      fill: var(--active-brand);
    }

    &.is-missing .radar-vertex__label {
      fill: #94a3b8;
    }
  }

  .radar-legend {
    position: relative;
    z-index: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 24px;
    color: #475569;
    font-size: 12.5px;
    font-weight: 600;

    span {
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }
  }

  .legend-bar {
    width: 18px;
    height: 3.5px;
    border-radius: 999px;

    &.is-model {
      background: linear-gradient(90deg, var(--active-brand), var(--active-brand-end));
    }

    &.is-compare {
      background: repeating-linear-gradient(
        90deg,
        var(--compare-color) 0 5px,
        transparent 5px 8px
      );
    }
  }

  /* 底部：无边框竖向能力列表 */
  .dim-list {
    display: flex;
    flex-direction: column;
    border-top: 1px solid rgba(15, 23, 42, 0.08);
  }

  .dim-entry {
    border-bottom: 1px solid rgba(15, 23, 42, 0.065);
    transition: background-color 0.14s ease;

    &.is-active,
    &.is-expanded {
      background: color-mix(in srgb, var(--active-brand) 5%, transparent);
    }

    &__row {
      display: grid;
      grid-template-columns: 126px minmax(140px, 1fr) 104px 190px;
      align-items: center;
      gap: 16px;
      width: 100%;
      min-block-size: 46px;
      padding: 10px 8px;
      border: 0;
      background: transparent;
      text-align: left;
      cursor: pointer;

      &:focus-visible {
        outline: 2px solid var(--active-brand);
        outline-offset: -2px;
      }
    }

    &__head {
      display: flex;
      align-items: center;
      gap: 8px;
      white-space: nowrap;
    }

    &__name {
      color: #1e293b;
      font-size: 13.5px;
      font-weight: 700;
    }

    &__rank {
      padding: 1px 7px;
      border-radius: 999px;
      background: var(--active-brand-soft);
      color: var(--active-brand);
      font-size: 11px;
      font-weight: 700;
      font-variant-numeric: tabular-nums;
    }

    &__track {
      position: relative;
      height: 7px;
      border-radius: 999px;
      background: rgba(100, 116, 148, 0.13);
    }

    &__fill {
      height: 100%;
      border-radius: inherit;
      background: linear-gradient(90deg, var(--active-brand) 0%, var(--active-brand-end) 100%);
      transition: width 0.28s ease;
    }

    &__marker {
      position: absolute;
      top: -3.5px;
      bottom: -3.5px;
      width: 2.5px;
      border-radius: 2px;
      background: var(--compare-color);
      transform: translateX(-50%);
      transition: left 0.28s ease;
    }

    &__scores {
      display: flex;
      align-items: baseline;
      justify-content: flex-end;
      gap: 7px;
      font-variant-numeric: tabular-nums;

      strong {
        color: #0f172a;
        font-size: 16px;
        font-weight: 800;

        &.is-muted {
          color: #94a3b8;
          font-size: 12.5px;
          font-weight: 500;
        }
      }
    }

    &__delta {
      min-width: 38px;
      text-align: right;
      font-size: 12px;
      font-weight: 700;

      &.is-up {
        color: #16a34a;
      }

      &.is-down {
        color: #dc2626;
      }
    }

    &__top-bench {
      color: #64748b;
      font-size: 12px;
      text-align: right;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;

      b {
        margin-left: 5px;
        color: #334155;
        font-weight: 700;
        font-variant-numeric: tabular-nums;
      }
    }

    &__benchmarks {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      padding: 0 8px 12px 8px;
    }

    &__empty {
      color: #94a3b8;
      font-size: 12px;
    }
  }

  .bench-pill {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    padding: 3px 9px;
    border-radius: 7px;
    background: var(--active-brand-soft);
    color: #334155;
    font-size: 11.5px;

    b {
      color: var(--active-brand);
      font-weight: 700;
      font-variant-numeric: tabular-nums;
    }
  }

  .canvas-footer {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
    color: #8490a6;
    font-size: 12px;

    a {
      color: var(--active-brand);
      font-weight: 600;
      text-decoration: none;

      &:hover {
        text-decoration: underline;
      }
    }
  }

  @container (max-width: 700px) {
    .index-strip {
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 14px 0;
    }

    .index-item:nth-child(3) {
      padding-left: 0;
      border-left: 0;
    }

    .dim-entry__row {
      grid-template-columns: 112px minmax(0, 1fr) 92px;
    }

    .dim-entry__top-bench {
      display: none;
    }
  }

  @media (max-width: 1020px) {
    .radar-layout {
      grid-template-columns: 1fr;
      gap: 20px;
    }

    .model-rail {
      position: static;
      padding-right: 0;
      padding-bottom: 14px;
      border-right: 0;
      border-bottom: 1px solid rgba(15, 23, 42, 0.08);

      &__list {
        max-height: 240px;
      }
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .rail-row,
    .sort-tab,
    .radar-hero-plot__aura,
    .radar-poly,
    .radar-grid__spoke,
    .radar-dot--model,
    .radar-vertex__label,
    .dim-entry,
    .dim-entry__fill,
    .dim-entry__marker {
      transition-duration: 0.01ms;
    }
  }
</style>
