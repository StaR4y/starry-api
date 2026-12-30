<script setup lang="ts">
  /**
   * 运行日志：插件的动静，像终端里跟着日志看一样，新的在最下面。停在底部时自动跟随，往上翻就不动，
   * 有新的会在角上提示。读取在 usePluginLogs；级别、来源、关键字只在这里，插件由页面保存在地址里。
   */
  import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
  import { Bottom, Brush, Download, Refresh, Search } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import FilterChips from './FilterChips.vue';
  import LogEntry from './LogEntry.vue';
  import { exportJson } from './exportJson';
  import { LEVELS, LOG_SOURCES, dayLabel, logSourceLabel } from './pluginMeta';
  import { usePluginLogs } from './usePluginLogs';

  const props = defineProps<{ plugin: string; plugins: string[] }>();
  const emit = defineEmits<{ filter: [change: { plugin?: string }] }>();

  // 插件每次读取接口都有一行 DEBUG，默认不显示，免得淹没别的
  const local = reactive({ level: 'INFO', source: '', q: '' });
  const typed = ref('');
  let typing: ReturnType<typeof setTimeout> | undefined;
  watch(typed, (value) => {
    clearTimeout(typing);
    typing = setTimeout(() => (local.q = value), 300);
  });

  const {
    shown,
    state,
    error,
    live,
    reloading,
    pending,
    cleared,
    older,
    loadingOlder,
    olderError,
    loadOlder,
    reload,
    clear,
  } = usePluginLogs(() => ({ plugin: props.plugin, ...local }));

  const levels = computed(() => [
    { value: '', label: t('全部') },
    ...LEVELS.filter((level) => level !== 'DEBUG').map((level) => ({
      value: level,
      label: level === 'ERROR' ? level : t('{p0} 及以上', { p0: level }),
      tone: level === 'ERROR' ? 'danger' : level === 'WARN' ? 'warning' : 'info',
    })),
  ]);
  const filtering = computed(() => !!(props.plugin || local.level || local.source || typed.value));

  /** 跨天的日志在换天的地方标出日期 */
  const rows = computed(() => {
    let day = '';
    return shown.value.map((entry) => {
      const label = dayLabel(entry.at);
      const first = label !== day;
      day = label;
      return { entry, day: first ? label : '' };
    });
  });

  /* ---------- 跟随最新 ---------- */

  const box = ref<HTMLElement | null>(null);
  const following = ref(true);
  const unseen = ref(0);

  function atBottom(element: HTMLElement) {
    return element.scrollHeight - element.scrollTop - element.clientHeight < 24;
  }

  function onScroll() {
    if (!box.value) return;
    following.value = atBottom(box.value);
    if (following.value) unseen.value = 0;
  }

  function toLatest() {
    following.value = true;
    unseen.value = 0;
    if (box.value) box.value.scrollTop = box.value.scrollHeight;
  }

  watch(
    () => shown.value.at(-1)?.sequence ?? 0,
    async (last, before) => {
      if (following.value) {
        await nextTick();
        toLatest();
      } else if (last > before) {
        // 按编号数：页面上的行数有上限，满了之后行数不变
        unseen.value += shown.value.filter((entry) => entry.sequence > before).length;
      }
    },
    { flush: 'post' },
  );
  /**
   * 翻出更早的、或最早的几行被挤掉时，正看着的那一行留在原处。浏览器大多自己会做，Safari 不会；
   * 停在最顶上点「加载更早的」时，别的浏览器也不会。
   */
  let anchor: { line: HTMLElement; offset: number } | null = null;
  watch(rows, () => {
    const view = box.value;
    anchor = null;
    if (!view || following.value) return;
    const line = [...view.querySelectorAll<HTMLElement>('.entry')].find(
      (item) => item.offsetTop - view.offsetTop + item.offsetHeight > view.scrollTop,
    );
    if (line) anchor = { line, offset: line.offsetTop - view.scrollTop };
  });
  watch(
    rows,
    () => {
      if (box.value && anchor?.line.isConnected) {
        box.value.scrollTop = anchor.line.offsetTop - anchor.offset;
      }
    },
    { flush: 'post' },
  );
  watch(
    () => [props.plugin, local.level, local.source, local.q],
    () => {
      following.value = true;
      unseen.value = 0;
    },
  );

  /** 清空之后接着跟最新的 */
  function startOver() {
    void clear();
    toLatest();
  }

  /* ---------- 高度 ---------- */

  const root = ref<HTMLElement | null>(null);
  const MIN_HEIGHT = 320;
  /** 框的下面到窗口底部还有卡片和页面的边距 */
  const BELOW = 44;

  /**
   * 框到窗口底部为止：最新的在最下面，页面不用滚就要看得到。上面有多高随外观、语言、窗口宽度和概览里的提示而变，所以量出来。
   * 高度变了，也还停在最新处。
   */
  const height = ref('');
  function fit() {
    if (!box.value) return;
    const top = box.value.getBoundingClientRect().top + window.scrollY;
    height.value = `${Math.round(Math.max(MIN_HEIGHT, window.innerHeight - top - BELOW))}px`;
    if (following.value) void nextTick(toLatest);
  }
  const resized = new ResizeObserver(fit);
  watch(box, fit, { flush: 'post' });
  onMounted(() => {
    // 上面的内容变高时，这一栏只是被推下去，自己的大小不变；变的是某一层外框，所以都看着
    for (let outer = root.value?.parentElement; outer; outer = outer.parentElement) {
      resized.observe(outer);
    }
    window.addEventListener('resize', fit);
  });

  function clearFilters() {
    typed.value = '';
    Object.assign(local, { level: '', source: '', q: '' });
    emit('filter', { plugin: '' });
  }

  onBeforeUnmount(() => {
    clearTimeout(typing);
    resized.disconnect();
    window.removeEventListener('resize', fit);
  });
</script>

<template>
  <section ref="root" class="logs" :aria-label="t('运行日志')">
    <div class="logs__bar">
      <div class="logs__line">
        <FilterChips v-model="local.level" :options="levels" :label="t('级别')" />
        <label class="logs__live" :class="{ 'is-broken': live && error }">
          <el-switch v-model="live" size="small" :aria-label="t('实时')" />
          <span>{{ live && error ? t('读取中断，正在重试') : t('实时') }}</span>
        </label>
      </div>
      <div class="logs__filters">
        <el-select
          v-model="local.source"
          class="logs__source"
          clearable
          :placeholder="t('全部来源')"
          :aria-label="t('来源')"
          @clear="local.source = ''"
        >
          <el-option
            v-for="item in LOG_SOURCES"
            :key="item"
            :value="item"
            :label="logSourceLabel(item)"
          />
        </el-select>
        <el-select
          class="logs__plugin"
          clearable
          filterable
          :model-value="plugin"
          :placeholder="t('全部插件')"
          :aria-label="t('筛选插件')"
          @update:model-value="emit('filter', { plugin: $event ?? '' })"
        >
          <el-option v-for="id in plugins" :key="id" :value="id" :label="id" />
        </el-select>
        <el-input
          v-model="typed"
          class="logs__search"
          clearable
          maxlength="100"
          :prefix-icon="Search"
          :placeholder="t('搜索事件、内容或异常')"
          :aria-label="t('搜索日志')"
        />
        <div class="logs__tools">
          <el-tooltip :content="t('刷新')" placement="top" :trigger-keys="[]">
            <el-button
              :icon="Refresh"
              :loading="reloading"
              :aria-label="t('刷新日志')"
              @click="reload"
            />
          </el-tooltip>
          <el-tooltip :content="t('清空显示，只看之后的')" placement="top" :trigger-keys="[]">
            <el-button
              :icon="Brush"
              :disabled="pending || !shown.length"
              :aria-label="t('清空显示，只看之后的')"
              @click="startOver"
            />
          </el-tooltip>
          <el-tooltip :content="t('导出显示的日志')" placement="top" :trigger-keys="[]">
            <el-button
              :icon="Download"
              :disabled="!shown.length"
              :aria-label="t('导出显示的日志')"
              @click="exportJson('plugin-logs', shown)"
            />
          </el-tooltip>
        </div>
      </div>
    </div>

    <el-skeleton v-if="state === 'loading'" :rows="6" animated />
    <el-result v-else-if="state === 'error'" icon="warning" :title="t('日志加载失败')" :sub-title="error">
      <template #extra>
        <el-button type="primary" :loading="reloading" @click="reload">
          {{ t('重新加载') }}
        </el-button>
      </template>
    </el-result>

    <div v-else class="logs__view surface-card">
      <div v-if="error && (!live || !shown.length)" class="logs__problem" role="alert">
        <span>{{ t('这一次没读到：{p0}', { p0: error }) }}</span>
        <el-button link type="primary" :loading="reloading" @click="reload">
          {{ t('重新加载') }}
        </el-button>
      </div>
      <div v-if="!shown.length && pending" class="logs__empty">{{ t('正在读取…') }}</div>
      <div v-else-if="!shown.length && cleared" class="logs__empty">
        <span>{{ t('已清空，新的日志会显示在这里') }}</span>
        <el-button link type="primary" @click="reload">{{ t('重新显示之前的') }}</el-button>
      </div>
      <div v-else-if="!shown.length && !error" class="logs__empty">
        <span>{{ filtering ? t('没有符合条件的日志') : t('暂无运行日志') }}</span>
        <el-button v-if="filtering" link type="primary" @click="clearFilters">
          {{ t('清除筛选') }}
        </el-button>
      </div>
      <!-- 展开堆栈会把内容撑高：toggle 事件不冒泡，用捕获来听，按展开后的位置决定还跟不跟 -->
      <div
        v-else-if="shown.length"
        ref="box"
        class="logs__box"
        :style="{ height }"
        role="log"
        tabindex="0"
        :aria-label="t('插件运行日志')"
        @scroll.passive="onScroll"
        @toggle.capture="onScroll"
      >
        <div v-if="older" class="logs__older">
          <span v-if="olderError" role="alert">
            {{ t('这一次没读到：{p0}', { p0: olderError }) }}
          </span>
          <el-button link type="primary" :loading="loadingOlder" @click="loadOlder">
            {{ t('加载更早的日志') }}
          </el-button>
        </div>
        <template v-for="row in rows" :key="row.entry.sequence">
          <p v-if="row.day" class="logs__day">{{ row.day }}</p>
          <LogEntry :entry="row.entry" :show-plugin="!plugin" />
        </template>
      </div>
      <button v-if="unseen > 0" type="button" class="logs__latest" @click="toLatest">
        <el-icon><Bottom /></el-icon>{{ t('{p0} 条新日志', { p0: unseen }) }}
      </button>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .logs {
    container: plugin-logs / inline-size;
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;

    &__bar {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }

    &__line {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 8px 16px;
    }

    &__live {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
      cursor: pointer;

      &.is-broken {
        color: var(--el-color-warning);
      }
    }

    &__filters {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
    }

    &__tools {
      display: flex;
      gap: 8px;
      margin-left: auto;

      .el-button {
        margin: 0;
      }
    }

    &__source {
      flex: 0 1 120px;
      min-width: 104px;
    }

    &__plugin {
      flex: 0 1 180px;
      min-width: 130px;
    }

    &__search {
      flex: 1 1 160px;
      min-width: 0;
    }

    &__view {
      position: relative;
      min-width: 0;
      overflow: hidden;
    }

    &__box {
      padding: 6px 0;
      overflow-y: auto;
      overscroll-behavior: contain;

      &:focus-visible {
        outline: 2px solid var(--kp-primary);
        outline-offset: -2px;
      }
    }

    &__day {
      margin: 6px 16px 4px;
      font-size: 11.5px;
      font-weight: 600;
      color: var(--kp-text-muted);
    }

    &__older {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: center;
      gap: 2px 14px;
      padding: 4px 16px 8px;
      font-size: 12.5px;

      span {
        color: var(--el-color-warning);
        overflow-wrap: anywhere;
      }
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 4px;
      padding: 44px 16px;
      font-size: 13px;
      color: var(--kp-text-muted);
    }

    &__problem {
      display: flex;
      flex-wrap: wrap;
      align-items: baseline;
      justify-content: space-between;
      gap: 4px 16px;
      padding: 10px 16px;
      font-size: 12.5px;
      color: var(--el-color-warning);
      background: color-mix(in srgb, var(--kp-warning) 8%, transparent);
      overflow-wrap: anywhere;
    }

    &__latest {
      position: absolute;
      right: 18px;
      bottom: 14px;
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 6px 14px;
      border: 0;
      border-radius: 999px;
      font: inherit;
      font-size: 12.5px;
      font-weight: 600;
      color: #fff;
      background: var(--kp-primary);
      box-shadow: var(--kp-shadow);
      cursor: pointer;

      &:focus-visible {
        outline: 2px solid var(--kp-text);
        outline-offset: 2px;
      }
    }
  }

  @container plugin-logs (max-width: 560px) {
    .logs__source,
    .logs__plugin {
      flex: 1 1 120px;
    }
  }
</style>
