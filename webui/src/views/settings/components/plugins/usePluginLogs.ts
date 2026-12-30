import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import { t } from '@/i18n';
import { pluginsApi, type PluginLog } from '@/api/plugins';
import { eventCodes, matchesLog, outcomeCodes, type LogFilter } from './pluginMeta';

/** 两次读取之间等多久；读取失败后等久一点再试 */
export const POLL_MS = 3_000;
export const RETRY_MS = 10_000;
/** 一次最多读多少条（后端的上限） */
export const BATCH = 500;
/** 页面上最多留多少条，更早的丢掉；后端内存里也只有这么多 */
export const KEEP = 2_000;
/** 新的一次没读完时，最多连着读几次；还有就等下一次 */
const ROUNDS = KEEP / BATCH;

/**
 * 运行日志的读取：打开时和换了筛选条件时读最新的一批，之后每隔几秒接着读新的；更早的往前翻。
 *
 * 读取失败不会关掉实时：保留已有的行，标出中断，过一会儿再试（插件重载、服务重启时都会断一下）。
 * 页面被藏起来时不读，回来马上补上。
 */
export function usePluginLogs(filter: () => LogFilter) {
  const entries = shallowRef<PluginLog[]>([]);
  const state = ref<'loading' | 'ready' | 'error'>('loading');
  const error = ref('');
  const live = ref(true);
  /** 人点了刷新，正在读；定时的读取不算 */
  const reloading = ref(false);
  /** 正在从头读：这时没有内容，不等于没有日志 */
  const pending = ref(false);
  /** 前面可能还有更早的 */
  const hasOlder = ref(false);
  const loadingOlder = ref(false);
  const olderError = ref('');
  /** 清空显示之后只看这之后的 */
  let floor = 0;
  const cleared = ref(false);
  let reading = false;
  let request = 0;
  /** 已经按现在的条件从头读过，往后只要接着读 */
  let whole = false;
  /** 每次从头来过都加一：往前翻的回答要是属于上一次的，就不要了 */
  let start = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let stopped = false;

  const shown = computed(() => entries.value.filter((entry) => matchesLog(entry, filter())));

  function conditions() {
    const { plugin, level, source, q } = filter();
    return {
      plugin,
      level,
      source,
      q: q.trim(),
      event: eventCodes(q).join(','),
      outcome: outcomeCodes(q).join(','),
      limit: BATCH,
    };
  }

  const last = () => entries.value.at(-1)?.sequence ?? floor;

  function restart() {
    start += 1;
    hasOlder.value = false;
    loadingOlder.value = false;
    olderError.value = '';
  }

  async function read(reset: boolean) {
    const id = ++request;
    const wanted = conditions();
    reading = true;
    if (reset) {
      pending.value = true;
      whole = false;
    }
    clearTimeout(timer);
    try {
      for (let round = 1; ; round += 1) {
        const fresh = reset && round === 1;
        const after = fresh ? floor : last();
        const found = await pluginsApi.logs({ ...wanted, after }, { silent: true });
        if (id !== request) return;
        if (fresh) {
          restart();
          whole = true;
          entries.value = found;
        } else if (found.length) {
          entries.value = [...entries.value, ...found].slice(-KEEP);
        }
        // 从 0 读起给的是最新的一批，前面可能还有；接着读给的是紧跟在后面的，读满了就还没完
        if (after === 0) hasOlder.value = found.length >= BATCH;
        if (after === 0 || found.length < BATCH || round >= ROUNDS) break;
      }
      state.value = 'ready';
      error.value = '';
    } catch (failure) {
      if (id !== request) return;
      error.value = failure instanceof Error ? failure.message : t('读取失败');
      if (state.value !== 'ready') state.value = 'error';
    } finally {
      if (id === request) {
        reading = false;
        pending.value = false;
        schedule();
      }
    }
  }

  /** 往前翻一批，接在最前面；同时照样读新的 */
  async function loadOlder() {
    const before = entries.value[0]?.sequence;
    if (!before || loadingOlder.value) return;
    const from = start;
    loadingOlder.value = true;
    olderError.value = '';
    try {
      const answer = await pluginsApi.logs({ ...conditions(), before }, { silent: true });
      if (from !== start) return;
      // 旧版本的服务不认识 before，给的还是最新的那些
      const found = answer.filter((entry) => entry.sequence < before);
      entries.value = [...found, ...entries.value].slice(-KEEP);
      hasOlder.value = found.length >= BATCH;
    } catch (failure) {
      if (from !== start) return;
      olderError.value = failure instanceof Error ? failure.message : t('读取失败');
    } finally {
      if (from === start) loadingOlder.value = false;
    }
  }

  function schedule() {
    clearTimeout(timer);
    if (stopped || !live.value) return;
    timer = setTimeout(tick, error.value ? RETRY_MS : POLL_MS);
  }

  function tick() {
    if (document.hidden) schedule();
    else void read(!whole);
  }

  function onVisible() {
    if (!document.hidden && live.value && !reading) tick();
  }

  /** 从头读一遍，也撤销「清空显示」 */
  async function reload() {
    floor = 0;
    cleared.value = false;
    reloading.value = true;
    try {
      await read(true);
    } finally {
      reloading.value = false;
    }
  }

  /** 只清空页面上的，后端的日志不动 */
  async function clear() {
    restart();
    const from = start;
    floor = last();
    entries.value = [];
    cleared.value = true;
    try {
      // 筛掉了没显示的也一起清掉：放宽条件时不该再冒出来，所以从后端此刻最新的一条算起
      const newest = (await pluginsApi.logs({ limit: 1 }, { silent: true })).at(-1);
      if (from === start) floor = Math.max(floor, newest?.sequence ?? 0);
    } catch {
      /* 那就从显示过的最后一条算起 */
    }
  }

  watch(filter, () => void read(true));
  watch(live, (on) => {
    if (on) void read(!whole);
    else clearTimeout(timer);
  });
  onMounted(() => {
    void read(true);
    document.addEventListener('visibilitychange', onVisible);
  });
  onBeforeUnmount(() => {
    stopped = true;
    request += 1;
    start += 1;
    clearTimeout(timer);
    document.removeEventListener('visibilitychange', onVisible);
  });

  return {
    entries,
    shown,
    state,
    error,
    live,
    reloading,
    pending,
    cleared,
    older: computed(() => hasOlder.value && entries.value.length < KEEP),
    loadingOlder,
    olderError,
    loadOlder,
    reload,
    clear,
  };
}
