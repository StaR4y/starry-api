<script setup lang="ts">
  /**
   * 活动：最近命中了至少一条规则的请求，每条写明协议、模型、Key、客户端，以及每条规则是否真的被宿主加进了请求。
   * 页面可见时每 5 秒读一次，离开页面或页面被藏起来就停。只有元数据，不含任何消息内容。
   */
  import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
  import { Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { isFailure, type InjectionEvent } from '@/api/promptInjection';
  import { formatDateTime } from '@/utils/format';
  import SectionHead from './SectionHead.vue';
  import { clockTime, formatBytes, protocolLabel, skipReasonLabel } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const INTERVAL_MS = 5_000;
  const panel = useInjectionPanel();

  const events = ref<InjectionEvent[]>([]);
  const loaded = ref(false);
  const loading = ref(false);
  const auto = ref(true);
  const failed = ref('');
  const ruleFilter = ref('');
  let timer: ReturnType<typeof setInterval> | undefined;
  let failures = 0;

  async function load(manual = false) {
    if (loading.value) return;
    loading.value = true;
    try {
      const result = await panel.client.activity(60);
      if (isFailure(result)) {
        failed.value = result.message;
        return;
      }
      events.value = result.events;
      loaded.value = true;
      failed.value = '';
      failures = 0;
    } catch {
      failures += 1;
      failed.value = t('读取失败');
      // 连着失败就不再自动读，免得一直弹提示；手动刷新还可以
      if (failures >= 2 && !manual) auto.value = false;
    } finally {
      loading.value = false;
    }
  }

  function tick() {
    if (!document.hidden && auto.value) void load();
  }

  onMounted(() => {
    void load();
    timer = setInterval(tick, INTERVAL_MS);
    document.addEventListener('visibilitychange', tick);
  });
  onBeforeUnmount(() => {
    clearInterval(timer);
    document.removeEventListener('visibilitychange', tick);
  });

  const ruleOptions = computed(() =>
    panel.rules.value.map((rule) => ({ value: rule.id, label: rule.name })),
  );

  const shown = computed(() =>
    ruleFilter.value
      ? events.value.filter((event) => event.rules.some((rule) => rule.id === ruleFilter.value))
      : events.value,
  );

  function keyText(event: InjectionEvent) {
    return event.keyId ? panel.keyLabel(event.keyId) : '—';
  }

  function chipTitle(rule: InjectionEvent['rules'][number]) {
    return rule.applied
      ? t('已注入 {p0}', { p0: formatBytes(rule.bytes) })
      : t('被宿主跳过：{p0}', { p0: skipReasonLabel(rule.reason) });
  }
</script>

<template>
  <section class="activity" :aria-label="t('活动')">
    <SectionHead :title="t('最近的请求')" :count="shown.length">
      <el-select
        v-model="ruleFilter"
        class="activity__filter"
        clearable
        :placeholder="t('全部规则')"
        :aria-label="t('按规则筛选')"
      >
        <el-option
          v-for="option in ruleOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
      <label class="activity__auto">
        <el-switch v-model="auto" size="small" :aria-label="t('自动刷新')" />
        <span>{{ t('自动刷新') }}</span>
      </label>
      <el-tooltip :content="t('刷新')" placement="top">
        <el-button :icon="Refresh" :loading="loading" :aria-label="t('刷新')" @click="load(true)" />
      </el-tooltip>
    </SectionHead>

    <el-alert
      v-if="failed && loaded"
      type="warning"
      show-icon
      :closable="false"
      :title="failed"
      class="activity__alert"
    />

    <el-skeleton v-if="!loaded && !failed" :rows="5" animated />
    <el-result v-else-if="!loaded" icon="warning" :title="t('活动加载失败')" :sub-title="failed">
      <template #extra>
        <el-button type="primary" @click="load(true)">{{ t('重新加载') }}</el-button>
      </template>
    </el-result>

    <div v-else-if="!shown.length" class="activity__empty surface-card">
      <strong>{{ events.length ? t('没有符合筛选的请求') : t('还没有请求经过') }}</strong>
      <p>
        {{
          t(
            '这里只记录命中了至少一条规则的请求；没命中的只计入概览里「命中的请求」的分母。重载插件或重置统计会清空。',
          )
        }}
      </p>
    </div>

    <ol v-else class="activity__list surface-card">
      <li v-for="event in shown" :key="event.seq" class="event">
        <time class="event__time" :datetime="event.at" :title="formatDateTime(event.at)">
          {{ clockTime(event.at) }}
        </time>
        <div class="event__request">
          <strong :title="event.model">{{ event.model || '—' }}</strong>
          <small>
            {{ protocolLabel(event.protocol) }}
            <template v-if="event.streaming"> · {{ t('流式') }}</template>
            <template v-if="event.hasTools"> · {{ t('带工具') }}</template>
          </small>
        </div>
        <div class="event__who">
          <span :title="keyText(event)">{{ keyText(event) }}</span>
          <small :title="event.agent">{{ event.agent || '—' }}</small>
        </div>
        <div class="event__rules">
          <span
            v-for="rule in event.rules"
            :key="rule.id"
            class="event__chip"
            :class="rule.applied ? 'is-applied' : 'is-skipped'"
            :title="chipTitle(rule)"
          >
            {{ rule.name
            }}<template v-if="!rule.applied"> · {{ skipReasonLabel(rule.reason) }}</template>
          </span>
        </div>
        <span class="event__bytes">{{ formatBytes(event.bytes) }}</span>
      </li>
    </ol>
  </section>
</template>

<style scoped lang="scss">
  .activity {
    container: pi-activity / inline-size;
    min-width: 0;

    &__filter {
      width: 180px;
    }

    &__auto {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      cursor: pointer;
    }

    &__alert {
      margin-bottom: 10px;
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 6px;
      padding: 40px 20px;
      text-align: center;

      strong {
        font-size: 15px;
        color: var(--kp-text);
      }

      p {
        max-width: 460px;
        margin: 0;
        font-size: 13px;
        line-height: 1.6;
        color: var(--kp-text-muted);
      }
    }

    &__list {
      margin: 0;
      padding: 4px 0;
      list-style: none;
    }
  }

  .event {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 4px 12px;
    padding: 10px 18px;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__time {
      grid-column: 1;
      grid-row: 1;
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }

    &__request,
    &__who {
      display: flex;
      flex-direction: column;
      grid-column: 1 / -1;
      min-width: 0;

      strong,
      span {
        overflow: hidden;
        font-size: 13px;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      strong {
        font-weight: 600;
      }

      small {
        overflow: hidden;
        font-size: 12px;
        color: var(--kp-text-muted);
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    &__rules {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      grid-column: 1 / -1;
    }

    &__chip {
      max-width: 100%;
      padding: 2px 8px;
      overflow: hidden;
      border: 1px solid color-mix(in srgb, var(--kp-success) 45%, transparent);
      border-radius: 6px;
      font-size: 12px;
      line-height: 18px;
      color: color-mix(in srgb, var(--kp-success) 80%, var(--kp-text));
      text-overflow: ellipsis;
      white-space: nowrap;
      background: color-mix(in srgb, var(--kp-success) 10%, transparent);

      &.is-skipped {
        border-color: color-mix(in srgb, var(--kp-warning) 55%, transparent);
        color: var(--el-color-warning);
        background: color-mix(in srgb, var(--kp-warning) 10%, transparent);
      }
    }

    &__bytes {
      grid-row: 1;
      grid-column: 2;
      font-size: 12.5px;
      font-variant-numeric: tabular-nums;
      color: var(--kp-text-muted);
    }
  }

  @container pi-activity (min-width: 760px) {
    .event {
      grid-template-columns: 78px minmax(0, 1.1fr) minmax(0, 1fr) minmax(0, 1.5fr) 72px;
      align-items: center;
      gap: 12px;

      &__time,
      &__request,
      &__who,
      &__rules,
      &__bytes {
        grid-row: auto;
        grid-column: auto;
      }

      &__bytes {
        text-align: right;
      }
    }
  }
</style>
