import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import { t } from '@/i18n';
import { pluginsApi, type PluginAudit } from '@/api/plugins';
import { actionCodes, matchesAudit, renewRows, sourceOf, type AuditFilter } from './pluginMeta';

/** 一次读多少条，再多的点「加载更早记录」 */
export const PAGE = 100;
/** 有调用还在执行时，隔多久重读一次。插件的调用记下来时已经开了几分钟，不急 */
export const FOLLOW_MS = 3_000;
export const FOLLOW_PLUGIN_MS = 30_000;

/**
 * 操作审计的读取：打开时、换了筛选条件时从最新的读起，往后翻页接在后面；有调用还在执行时隔几秒重读最新的一页，等到结果为止。
 *
 * 列表里的记录总是符合当前条件的：条件换了而没读到，就清空并显示原因；条件没变、只是刷新失败，才留着已有的。
 */
export function usePluginAudit(filter: () => AuditFilter) {
  const rows = shallowRef<PluginAudit[]>([]);
  const state = ref<'loading' | 'ready' | 'error'>('loading');
  const error = ref('');
  const refreshing = ref(false);
  const loadingMore = ref(false);
  /** 可能还有更早的 */
  const more = ref(false);
  const moreError = ref('');
  /** 条件已经换了，列表里还是上一个条件的，正在读 */
  const stale = ref(false);
  /** 列表里的记录是按什么条件读来的 */
  let shownFor = '';
  let request = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let gone = false;

  const shown = computed(() => rows.value.filter((row) => matchesAudit(row, filter())));

  function conditions() {
    const { q, ...exact } = filter();
    return { ...exact, q: q.trim(), action: actionCodes(q).join(',') };
  }

  async function read(older: boolean) {
    // 正在从头读的时候不往后翻：新读到的会被当成过期的丢掉，更早的接到旧列表后面
    if (older && (refreshing.value || loadingMore.value)) return;
    const id = ++request;
    clearTimeout(timer);
    const wanted = conditions();
    const key = JSON.stringify(wanted);
    refreshing.value = !older;
    loadingMore.value = older;
    stale.value = key !== shownFor;
    moreError.value = '';
    try {
      const found = await pluginsApi.audit(
        // 后端按编号翻页；页面上按时间排，所以取最小的编号，不是最下面那行的
        { ...wanted, before: older ? (rows.value.at(-1)?.id ?? 0) : 0, limit: PAGE },
        { silent: true },
      );
      if (id !== request) return;
      rows.value = older ? [...rows.value, ...found] : found;
      more.value = found.length >= PAGE;
      shownFor = key;
      state.value = 'ready';
      error.value = '';
    } catch (failure) {
      if (id !== request) return;
      const reason = failure instanceof Error ? failure.message : t('读取失败');
      if (older) {
        moreError.value = reason;
        return;
      }
      error.value = reason;
      if (key !== shownFor) {
        rows.value = [];
        more.value = false;
        shownFor = '';
        state.value = 'error';
      }
    } finally {
      if (id === request) {
        refreshing.value = false;
        loadingMore.value = false;
        stale.value = false;
        follow();
      }
    }
  }

  /** 页面自己重读最新的一页，不转圈；没读到就留着原来的，下次再试 */
  async function renew() {
    if (state.value !== 'ready' || refreshing.value || loadingMore.value) return;
    const id = ++request;
    clearTimeout(timer);
    try {
      const found = await pluginsApi.audit({ ...conditions(), before: 0, limit: PAGE }, { silent: true });
      if (id !== request) return;
      const renewed = renewRows(rows.value, found, found.length >= PAGE);
      rows.value = renewed.rows;
      more.value = renewed.joined ? more.value : found.length >= PAGE;
      error.value = '';
    } catch {
      /* 刷新按钮会说明原因 */
    } finally {
      if (id === request) follow();
    }
  }

  function follow() {
    clearTimeout(timer);
    // 重读只管最新的一页，更早的没有等的必要
    const running = rows.value.slice(0, PAGE).filter((row) => row.running);
    if (gone || !running.length) return;
    const soon = running.some((row) => sourceOf(row) === 'MANAGEMENT');
    timer = setTimeout(
      () => (document.hidden ? follow() : void renew()),
      soon ? FOLLOW_MS : FOLLOW_PLUGIN_MS,
    );
  }

  const refresh = () => read(false);
  const loadMore = () => read(true);

  watch(filter, () => void refresh());
  onMounted(() => void refresh());
  onBeforeUnmount(() => {
    gone = true;
    request += 1;
    clearTimeout(timer);
  });

  return {
    rows: shown,
    state,
    error,
    refreshing,
    loadingMore,
    more,
    moreError,
    stale,
    refresh,
    renew,
    loadMore,
  };
}
