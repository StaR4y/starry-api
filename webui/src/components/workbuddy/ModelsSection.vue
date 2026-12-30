<script setup lang="ts">
  /**
   * 模型：宿主里 WorkBuddy 厂商下有多少个、启用多少个；「未定价」的（要先在「定价」里设价才能计费）和
   * 「上游已下线」的（宿主里的条目保留，不会被同步删掉）各列出上游 id。标题里的数量是插件给的总数，
   * 列表只列前面一部分（状态大时更少），多出来的写「还有 K 个没列出」。同步按钮在抽屉顶部的总览里。
   */
  import { computed, ref } from 'vue';
  import { t } from '@/i18n';
  import { formatNumber } from '@/utils/format';
  import WbSectionHead from './WbSectionHead.vue';
  import { hostModelId, unlistedNote, visibleItems } from './workbuddyMeta';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  /** 一个列表先显示这么多个，其余折起来 */
  const FOLDED = 12;

  const panel = useWorkBuddyPanel();
  const models = computed(() => panel.state.value?.models ?? null);
  const prefix = computed(() => panel.state.value?.vendor.modelPrefix ?? 'workbuddy-');

  const unpricedOpen = ref(false);
  const offlineOpen = ref(false);
  const unpriced = computed(() =>
    visibleItems(models.value?.unpriced ?? [], unpricedOpen.value, FOLDED),
  );
  const offline = computed(() =>
    visibleItems(models.value?.offline ?? [], offlineOpen.value, FOLDED),
  );
  /** 总数比插件列出来的多时，多出来的没有 id 可看 */
  const unpricedUnlisted = computed(() =>
    models.value ? unlistedNote(models.value.unpricedCount, models.value.unpriced.length) : '',
  );
  const offlineUnlisted = computed(() =>
    models.value ? unlistedNote(models.value.offlineCount, models.value.offline.length) : '',
  );
</script>

<template>
  <section v-if="models" class="models" :aria-label="t('模型')">
    <WbSectionHead :title="t('模型')" :count="models.count" />

    <div class="models__card surface-card">
      <p class="models__summary">
        <span>{{
          t('启用 {p0} / 共 {p1}', {
            p0: formatNumber(models.enabled),
            p1: formatNumber(models.count),
          })
        }}</span>
        <span v-if="models.hostCatalogRoom >= 0">
          {{ t('宿主目录还能再加 {p0} 个', { p0: formatNumber(models.hostCatalogRoom) }) }}
        </span>
      </p>

      <div v-if="models.unpricedCount > 0" class="group">
        <h4>
          {{ t('未定价') }}
          <span>{{ formatNumber(models.unpricedCount) }}</span>
        </h4>
        <p>{{ t('这些模型要先在「模型管理」里设价，才能计费。') }}</p>
        <ul v-if="unpriced.shown.length" class="chips" :aria-label="t('未定价')">
          <li v-for="id in unpriced.shown" :key="id" :title="hostModelId(prefix, id)">{{ id }}</li>
        </ul>
        <button
          v-if="unpriced.hidden > 0 || unpricedOpen"
          type="button"
          class="group__more"
          :aria-expanded="unpricedOpen"
          @click="unpricedOpen = !unpricedOpen"
        >
          {{ unpricedOpen ? t('收起') : t('展开全部（{p0}）', { p0: models.unpriced.length }) }}
        </button>
        <p v-if="unpricedUnlisted" class="group__unlisted">{{ unpricedUnlisted }}</p>
      </div>

      <div v-if="models.offlineCount > 0" class="group">
        <h4>
          {{ t('上游已下线') }}
          <span>{{ formatNumber(models.offlineCount) }}</span>
        </h4>
        <p>{{ t('上游不再提供。宿主里的条目保留，可以在模型管理里停用或删除。') }}</p>
        <ul v-if="offline.shown.length" class="chips is-offline" :aria-label="t('上游已下线')">
          <li v-for="id in offline.shown" :key="id" :title="hostModelId(prefix, id)">{{ id }}</li>
        </ul>
        <button
          v-if="offline.hidden > 0 || offlineOpen"
          type="button"
          class="group__more"
          :aria-expanded="offlineOpen"
          @click="offlineOpen = !offlineOpen"
        >
          {{ offlineOpen ? t('收起') : t('展开全部（{p0}）', { p0: models.offline.length }) }}
        </button>
        <p v-if="offlineUnlisted" class="group__unlisted">{{ offlineUnlisted }}</p>
      </div>

      <p v-if="models.unpricedCount === 0 && models.offlineCount === 0" class="models__ok">
        {{
          models.count > 0
            ? t('所有模型都有标价，上游也没有下线的模型。')
            : t('还没有模型。点上面的「同步模型」。')
        }}
      </p>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .models {
    min-width: 0;

    &__link {
      font-size: 13px;
      color: var(--kp-primary);
      text-decoration: none;

      &:hover {
        text-decoration: underline;
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: 2px;
        border-radius: 4px;
      }
    }

    &__card {
      padding: 14px 18px;
    }

    &__summary {
      display: flex;
      flex-wrap: wrap;
      gap: 2px 18px;
      margin: 0;
      font-size: 13px;
      color: var(--kp-text-secondary);
    }

    &__ok {
      margin: 12px 0 0;
      font-size: 13px;
      color: var(--kp-text-muted);
    }
  }

  .group {
    margin-top: 14px;
    padding-top: 12px;
    border-top: 1px solid var(--kp-divider);

    h4 {
      display: flex;
      align-items: baseline;
      gap: 8px;
      margin: 0;
      font-size: 13.5px;
      font-weight: 600;
      color: var(--kp-text);

      span {
        font-size: 12.5px;
        font-weight: 500;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text-muted);
      }
    }

    p {
      margin: 4px 0 8px;
      font-size: 12.5px;
      line-height: 1.55;
      color: var(--kp-text-muted);
    }

    p.group__unlisted {
      margin: 8px 0 0;
    }

    &__more {
      margin-top: 8px;
      padding: 0;
      border: 0;
      font: inherit;
      font-size: 12.5px;
      color: var(--kp-primary);
      background: none;
      cursor: pointer;

      &:hover {
        text-decoration: underline;
      }

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: 2px;
        border-radius: 4px;
      }
    }
  }

  .chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin: 0;
    padding: 0;
    list-style: none;

    li {
      max-width: 100%;
      padding: 2px 9px;
      overflow: hidden;
      border: 1px solid color-mix(in srgb, var(--kp-warning) 50%, transparent);
      border-radius: 6px;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12px;
      line-height: 20px;
      color: var(--kp-text);
      text-overflow: ellipsis;
      white-space: nowrap;
      background: color-mix(in srgb, var(--kp-warning) 10%, transparent);
    }

    &.is-offline li {
      border-color: var(--el-border-color);
      color: var(--kp-text-secondary);
      background: color-mix(in srgb, var(--kp-text-muted) 10%, transparent);
    }
  }
</style>
