<script setup lang="ts">
  import { t } from '@/i18n';
  /** 模型天梯数据源、同步节奏与手动刷新。 */
  import { computed, onMounted, reactive, ref } from 'vue';
  import { ElMessage } from 'element-plus';
  import { Check, Refresh, Trophy, Upload } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import { modelRankingApi } from '@/api';
  import { useRankingStore } from '@/stores/ranking';
  import { formatDateTime } from '@/utils/format';
  import type { ModelRankingBenchmark, ModelRankingSettings } from '@/types/api';

  const ranking = useRankingStore();

  const loading = ref(false);
  const saving = ref(false);
  const syncing = ref(false);
  const settings = ref<ModelRankingSettings | null>(null);

  const form = reactive({
    enabled: true,
    remoteRefreshEnabled: true,
    maxEntries: 12,
    programbenchUrl: '',
    frontierbenchUrl: '',
    radarUrl: '',
    radarMaxAgeDays: 180,
    radarMinElo: 64,
    radarMinDimensionElo: 60,
    radarMinVotes: 15,
    radarRequireFullDimensions: true,
  });

  const labels: Record<ModelRankingBenchmark, string> = {
    programbench: 'ProgramBench',
    radar: t('模型六维图'),
    frontierbench: 'FrontierBench',
  };

  const benchmarks = computed(() => settings.value?.benchmarks ?? []);

  function apply(next: ModelRankingSettings) {
    settings.value = next;
    form.enabled = next.enabled;
    ranking.replace(next.enabled);
    form.remoteRefreshEnabled = next.remoteRefreshEnabled;
    form.maxEntries = next.maxEntries;
    form.programbenchUrl = next.programbenchUrl;
    form.frontierbenchUrl = next.frontierbenchUrl;
    form.radarUrl = next.radarUrl ?? '';
    form.radarMaxAgeDays = next.radarMaxAgeDays ?? 180;
    form.radarMinElo = next.radarMinElo ?? 64;
    form.radarMinDimensionElo = next.radarMinDimensionElo ?? 60;
    form.radarMinVotes = next.radarMinVotes ?? 15;
    form.radarRequireFullDimensions = next.radarRequireFullDimensions ?? true;
  }

  async function load() {
    loading.value = true;
    try {
      apply(await modelRankingApi.settings());
    } finally {
      loading.value = false;
    }
  }

  async function save() {
    saving.value = true;
    try {
      apply(
        await modelRankingApi.update({
          enabled: form.enabled,
          remoteRefreshEnabled: form.remoteRefreshEnabled,
          maxEntries: form.maxEntries,
          programbenchUrl: form.programbenchUrl.trim(),
          frontierbenchUrl: form.frontierbenchUrl.trim(),
          radarUrl: form.radarUrl.trim(),
          radarMaxAgeDays: form.radarMaxAgeDays,
          radarMinElo: form.radarMinElo,
          radarMinDimensionElo: form.radarMinDimensionElo,
          radarMinVotes: form.radarMinVotes,
          radarRequireFullDimensions: form.radarRequireFullDimensions,
        }),
      );
      ElMessage.success(t('天梯设置已保存'));
    } finally {
      saving.value = false;
    }
  }

  async function syncNow() {
    syncing.value = true;
    try {
      apply(await modelRankingApi.refresh());
      if (settings.value?.lastError) {
        ElMessage.warning(t('部分榜单同步失败，已保留可用数据'));
      } else {
        ElMessage.success(t('天梯数据已同步'));
      }
    } finally {
      syncing.value = false;
    }
  }

  function statusType(due: boolean, fetchedAt: string | null) {
    if (!fetchedAt) return 'info';
    return due ? 'warning' : 'success';
  }

  function statusText(due: boolean, fetchedAt: string | null) {
    if (!fetchedAt) return t('内置快照');
    return due ? t('待同步') : t('已同步');
  }

  onMounted(load);
</script>

<template>
  <PageSection :title="t('模型天梯')" :subtitle="t('内容与界面')" :icon="Trophy">
    <template #actions>
      <el-button :icon="Refresh" :loading="loading" @click="load">{{ t('刷新') }}</el-button>
      <el-button :icon="Upload" :loading="syncing" @click="syncNow">{{ t('立即同步') }}</el-button>
      <el-button type="primary" :icon="Check" :loading="saving" @click="save">
        {{
          t('保存')
        }}
      </el-button>
    </template>

    <el-skeleton v-if="loading && !settings" :rows="8" animated />
    <el-form v-else :model="form" label-position="top" class="smtp-form">
      <section class="smtp-section">
        <div class="smtp-grid">
          <el-form-item :label="t('启用模型天梯')">
            <el-switch v-model="form.enabled" />
          </el-form-item>
        </div>
      </section>

      <section class="smtp-section">
        <h3>{{ t('同步状态') }}</h3>
        <div class="status-grid">
          <article v-for="item in benchmarks" :key="item.benchmark" class="status-card">
            <div class="status-card__head">
              <strong>{{ labels[item.benchmark] }}</strong>
              <el-tag :type="statusType(item.due, item.fetchedAt)" effect="plain" size="small">
                {{ statusText(item.due, item.fetchedAt) }}
              </el-tag>
            </div>
            <p>{{ item.title }}</p>
            <p class="text-secondary">
              {{ formatDateTime(item.fetchedAt, t('尚未从远程同步')) }} · {{ item.entryCount }}
              {{ t('条') }}
            </p>
          </article>
        </div>
        <p v-if="settings?.lastError" class="sync-error">{{ settings.lastError }}</p>
      </section>

      <section class="smtp-section">
        <h3>{{ t('自动同步') }}</h3>
        <div class="smtp-grid">
          <el-form-item :label="t('每日自动拉取')">
            <el-switch v-model="form.remoteRefreshEnabled" />
          </el-form-item>
          <el-form-item :label="t('展示条数 {p0}', { p0: form.maxEntries })">
            <el-slider v-model="form.maxEntries" :min="5" :max="20" :step="1" />
          </el-form-item>
          <el-form-item :label="t('定时任务')">
            <el-input :model-value="settings?.refreshCron || '0 40 4 * * *'" disabled />
          </el-form-item>
        </div>
      </section>

      <section class="smtp-section">
        <h3>{{ t('模型六维图上榜前提') }}</h3>
        <p class="section-hint">
          {{
            t('候选模型需同时满足发布时间与能力门槛方可入榜，数值设为 0 表示不限；保存后点击「立即同步」重新生成榜单。')
          }}
        </p>
        <div class="smtp-grid">
          <el-form-item :label="t('发布时间窗口（天）')">
            <el-input-number
              v-model="form.radarMaxAgeDays"
              :min="0"
              :max="730"
              :step="30"
              controls-position="right"
              class="criteria-input"
            />
          </el-form-item>
          <el-form-item :label="t('最低综合评分')">
            <el-input-number
              v-model="form.radarMinElo"
              :min="0"
              :max="2000"
              :step="1"
              controls-position="right"
              class="criteria-input"
            />
          </el-form-item>
          <el-form-item :label="t('单维能力底线')">
            <el-input-number
              v-model="form.radarMinDimensionElo"
              :min="0"
              :max="2000"
              :step="1"
              controls-position="right"
              class="criteria-input"
            />
          </el-form-item>
          <el-form-item :label="t('最低实测项数 / 票数')">
            <el-input-number
              v-model="form.radarMinVotes"
              :min="0"
              :max="100000"
              :step="5"
              controls-position="right"
              class="criteria-input"
            />
          </el-form-item>
          <el-form-item :label="t('要求六维评测完整')">
            <el-switch v-model="form.radarRequireFullDimensions" />
          </el-form-item>
        </div>
      </section>

      <section class="smtp-section">
        <h3>{{ t('数据源') }}</h3>
        <div class="smtp-grid smtp-grid--urls">
          <el-form-item :label="t('ProgramBench 地址')">
            <el-input
              v-model="form.programbenchUrl"
              placeholder="https://raw.githubusercontent.com/..."
            />
          </el-form-item>
          <el-form-item :label="t('模型六维图地址')">
            <el-input
              v-model="form.radarUrl"
              placeholder="https://aihot.news/leaderboard"
            />
          </el-form-item>
          <el-form-item :label="t('FrontierBench 地址')">
            <el-input
              v-model="form.frontierbenchUrl"
              placeholder="https://raw.githubusercontent.com/..."
            />
          </el-form-item>
        </div>
      </section>
    </el-form>
  </PageSection>
</template>

<style scoped lang="scss">
  .smtp-form {
    display: grid;
    gap: 22px;
  }

  .smtp-section {
    & + & {
      padding-top: 22px;
      border-top: 1px solid var(--kp-divider);
    }

    h3 {
      margin: 0 0 14px;
      font-size: 15px;
      font-weight: 650;
      letter-spacing: 0;
    }
  }

  .smtp-grid {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 16px;

    &--urls {
      grid-template-columns: 1fr;
    }

    :deep(.el-form-item) {
      margin-bottom: 0;
    }

    :deep(.el-slider) {
      margin: 0 10px;
    }
  }

  .status-grid {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 12px;
  }

  .status-card {
    padding: 14px 16px;
    background: rgba(255, 255, 255, 0.46);
    border: 1px solid var(--kp-divider);
    border-radius: 12px;

    &__head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      margin-bottom: 8px;
    }

    p {
      margin: 0;
      font-size: 13px;
      line-height: 1.55;
    }
  }

  .sync-error {
    margin: 12px 0 0;
    font-size: 13px;
    color: var(--kp-danger);
  }

  .section-hint {
    margin: -6px 0 14px;
    font-size: 12.5px;
    line-height: 1.5;
    color: var(--kp-text-muted);
  }

  .criteria-input {
    width: 100%;
  }

  @media (max-width: 720px) {
    .smtp-grid,
    .status-grid {
      grid-template-columns: 1fr;
    }
  }
</style>
