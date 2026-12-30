import { computed, inject, onBeforeUnmount, provide, reactive, ref, type InjectionKey } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { t } from '@/i18n';
import { ApiError } from '@/utils/http';
import { apiKeysApi } from '@/api/apiKeys';
import { modelsApi } from '@/api/models';
import {
  injectionClient,
  isFailure,
  type InjectionClient,
  type InjectionRule,
  type InjectionRuleSummary,
  type InjectionState,
  type InjectionTemplateDraft,
  type InjectionTemplateSummary,
  type RpcFailure,
  type RpcResult,
} from '@/api/promptInjection';
import type { ApiKey } from '@/types/api';
import {
  DEFAULT_LIMITS,
  cleanRule,
  emptyRule,
  normalizeState,
  type LabelContext,
  type ModelOption,
} from './promptInjectionMeta';

/** 状态每隔这么久读一次（页面不可见时暂停） */
const STATE_INTERVAL_MS = 15_000;

export type PanelPhase = 'loading' | 'ready' | 'unavailable' | 'error';

/**
 * 面板的数据与操作：状态读取（每 15 秒、页面可见时）、规则与模板的增删改、总开关、统计重置。
 * 没有草稿：每个操作立刻调 RPC，成功后重新读状态。HTTP 层的错误由全局拦截器提示，
 * 这里只处理插件在返回值里报告的失败（ok:false）。
 */
export function createInjectionPanel(pluginId: string, initialModels: ModelOption[]) {
  const client: InjectionClient = injectionClient(pluginId);
  const state = ref<InjectionState | null>(null);
  const phase = ref<PanelPhase>('loading');
  const errorMessage = ref('');
  const refreshing = ref(false);
  /** 已经读到过状态之后连不上插件（多半是正在重载）：页面和编辑中的内容都留着，只在顶上提示 */
  const offline = ref(false);
  const busy = reactive(new Set<string>());
  const models = ref<ModelOption[]>(initialModels);
  const keys = ref<ApiKey[]>([]);
  let timer: ReturnType<typeof setInterval> | undefined;
  let loading = false;
  /** 读取进行中又有人要读：这一次读完再读一次，免得操作之后读到操作之前的状态 */
  let again = false;
  /** 连续读取失败的次数；连着失败就先不再自动读，免得每 15 秒弹一次提示 */
  let failureStreak = 0;

  const rules = computed(() => state.value?.rules ?? []);
  const templates = computed(() => state.value?.templates ?? []);
  const limits = computed(() => state.value?.limits ?? DEFAULT_LIMITS);
  const keyById = computed(() => new Map(keys.value.map((key) => [key.keyId, key])));

  /** API Key 的显示名：名称 · 前缀…，已删除的 Key 显示 id */
  function keyLabel(keyId: string): string {
    const key = keyById.value.get(keyId);
    if (!key) return keyId;
    return key.keyPrefix ? `${key.name} · ${key.keyPrefix}…` : key.name;
  }
  const labelContext: LabelContext = { keyName: keyLabel };

  function isBusy(key: string) {
    return busy.has(key);
  }

  async function guarded<T>(key: string, action: () => Promise<T>): Promise<T | null> {
    if (busy.has(key)) return null;
    busy.add(key);
    try {
      return await action();
    } catch (error) {
      // 经 HTTP 失败的请求，全局拦截器已经提示过；插件返回了读不懂的内容这类不是 HTTP 错误，要自己说
      if (error instanceof ApiError && error.status === undefined) ElMessage.error(error.message);
      return null;
    } finally {
      busy.delete(key);
    }
  }

  function describe(error: unknown): string {
    return error instanceof ApiError ? error.message : t('服务暂时不可用');
  }

  /* ---------- 读取 ---------- */

  async function load(initial = false): Promise<void> {
    if (loading) {
      again = true;
      return;
    }
    loading = true;
    if (initial) phase.value = 'loading';
    else refreshing.value = true;
    try {
      const result = await client.state();
      if (isFailure(result)) {
        if (!state.value) {
          errorMessage.value = result.message;
          phase.value = 'error';
        }
        return;
      }
      state.value = normalizeState(result);
      phase.value = 'ready';
      errorMessage.value = '';
      offline.value = false;
      failureStreak = 0;
    } catch (error) {
      failureStreak += 1;
      if (
        error instanceof ApiError &&
        (error.status === 404 || error.code === 'PLUGIN_SETTINGS_UNAVAILABLE')
      ) {
        // 页面上已经有内容时不能整页换成「没有在运行」：那会把打开着的编辑器连同没保存的修改一起卸掉
        if (state.value) offline.value = true;
        else phase.value = 'unavailable';
      } else if (!state.value || initial) {
        errorMessage.value = describe(error);
        phase.value = 'error';
      }
    } finally {
      loading = false;
      refreshing.value = false;
      if (again) {
        again = false;
        void load();
      }
    }
  }

  async function loadCatalogs(): Promise<void> {
    const [keyList, modelList] = await Promise.all([
      apiKeysApi.list().catch(() => [] as ApiKey[]),
      models.value.length ? Promise.resolve(null) : modelsApi.list().catch(() => null),
    ]);
    keys.value = keyList;
    if (modelList) {
      models.value = modelList.map((model) => ({
        id: model.id,
        name: model.name,
        provider: model.provider,
      }));
    }
  }

  function refreshIfVisible() {
    if (!document.hidden && phase.value === 'ready' && failureStreak < 3) void load();
  }

  function start() {
    document.addEventListener('visibilitychange', refreshIfVisible);
    timer = setInterval(refreshIfVisible, STATE_INTERVAL_MS);
    void load(true);
    void loadCatalogs();
  }

  function stop() {
    document.removeEventListener('visibilitychange', refreshIfVisible);
    clearInterval(timer);
  }

  /* ---------- 操作 ---------- */

  function fail(failure: RpcFailure) {
    ElMessage.error(failure.message || t('操作失败'));
  }

  /** 插件报告失败时提示并返回 false；成功时重新读状态 */
  async function settle(result: RpcResult | null, success?: string): Promise<boolean> {
    if (!result) return false;
    if (isFailure(result)) {
      fail(result);
      await load();
      return false;
    }
    if (success) ElMessage.success(success);
    await load();
    return true;
  }

  async function setEnabled(enabled: boolean): Promise<boolean> {
    const result = await guarded('master', () => client.saveSettings({ enabled }));
    return settle(result);
  }

  async function setTimezone(timezone: string): Promise<boolean> {
    const result = await guarded('timezone', () => client.saveSettings({ timezone }));
    return settle(result, t('已保存'));
  }

  async function toggleRule(rule: InjectionRuleSummary, enabled: boolean): Promise<boolean> {
    const previous = rule.enabled;
    rule.enabled = enabled;
    const result = await guarded(`rule:${rule.id}`, () => client.toggleRule(rule.id, enabled));
    if (!result || isFailure(result)) rule.enabled = previous;
    return settle(result);
  }

  /** 读一条规则的完整内容（带正文）和这一版的修订号；找不到或失败返回 null */
  async function fetchRuleVersion(
    id: string,
  ): Promise<{ rule: InjectionRule; revision: string } | null> {
    const result = await guarded(`rule:${id}`, () => client.getRule(id));
    if (!result) return null;
    if (isFailure(result)) {
      fail(result);
      await load();
      return null;
    }
    return { rule: result.rule, revision: result.revision ?? '' };
  }

  /** 读一条规则的完整内容（带正文）；找不到或失败返回 null */
  async function fetchRule(id: string): Promise<InjectionRule | null> {
    return (await fetchRuleVersion(id))?.rule ?? null;
  }

  /** 保存规则；失败时把插件的原因交回给编辑器（落到对应表单项），不弹提示 */
  async function saveRule(
    rule: InjectionRule,
    insertAt?: number,
    refresh = true,
    ifRevision?: string,
  ): Promise<{ ok: true; rule: InjectionRule } | RpcFailure | null> {
    const cleaned = cleanRule(rule);
    const result = await guarded(`rule:${cleaned.id || 'new'}`, () =>
      client.saveRule(cleaned, insertAt, ifRevision || undefined),
    );
    if (!result) return null;
    if (isFailure(result)) return result;
    if (refresh) await load();
    return { ok: true, rule: result.rule };
  }

  async function removeRule(rule: InjectionRuleSummary): Promise<boolean> {
    const confirmed = await ElMessageBox.confirm(
      t('删除规则「{p0}」？删除后这条规则的统计也一并消失，不能恢复。', { p0: rule.name }),
      t('删除规则'),
      { type: 'warning', confirmButtonText: t('删除'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return false;
    const result = await guarded(`rule:${rule.id}`, () => client.deleteRule(rule.id));
    return settle(result, t('已删除'));
  }

  /** 拖拽或菜单改顺序：先在本地换好位置，失败再读回来 */
  async function reorder(ids: string[]): Promise<boolean> {
    if (state.value) {
      const byId = new Map(state.value.rules.map((rule) => [rule.id, rule]));
      const next = ids
        .map((id) => byId.get(id))
        .filter((rule): rule is InjectionRuleSummary => !!rule);
      if (next.length === state.value.rules.length) {
        state.value.rules = next.map((rule, index) => ({ ...rule, index }));
      }
    }
    const result = await guarded('order', () => client.orderRules(ids));
    return settle(result);
  }

  async function saveTemplate(
    draft: InjectionTemplateDraft,
    refresh = true,
  ): Promise<{ ok: true; template: InjectionTemplateSummary } | RpcFailure | null> {
    const result = await guarded(`template:${draft.id || 'new'}`, () => client.saveTemplate(draft));
    if (!result) return null;
    if (isFailure(result)) return result;
    if (refresh) await load();
    return { ok: true, template: result.template };
  }

  async function removeTemplate(template: InjectionTemplateSummary): Promise<boolean> {
    const confirmed = await ElMessageBox.confirm(
      template.usedBy > 0
        ? t('模板「{p0}」还被 {p1} 条规则引用，删除会被拒绝。', {
            p0: template.name,
            p1: template.usedBy,
          })
        : t('删除模板「{p0}」？不能恢复。', { p0: template.name }),
      t('删除模板'),
      { type: 'warning', confirmButtonText: t('删除'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return false;
    const result = await guarded(`template:${template.id}`, () =>
      client.deleteTemplate(template.id),
    );
    return settle(result, t('已删除'));
  }

  async function restoreTemplate(template: InjectionTemplateSummary): Promise<boolean> {
    const confirmed = await ElMessageBox.confirm(
      t('还原模板「{p0}」？你保存的修改会被内置版本取代。', { p0: template.name }),
      t('还原模板'),
      { type: 'warning', confirmButtonText: t('还原'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return false;
    const result = await guarded(`template:${template.id}`, () =>
      client.resetTemplate(template.id),
    );
    return settle(result, t('已还原'));
  }

  async function resetStats(): Promise<boolean> {
    const confirmed = await ElMessageBox.confirm(
      t('清零所有规则的命中统计，并清空最近的活动记录？'),
      t('重置统计'),
      { type: 'warning', confirmButtonText: t('重置'), cancelButtonText: t('取消') },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return false;
    const result = await guarded('stats', () => client.resetStats());
    return settle(result, t('统计已重置'));
  }

  /* ---------- 规则编辑器：任何一页都可以打开它 ---------- */

  const editor = reactive({
    visible: false,
    /** 要编辑的规则；id 为空或不在列表里就是新建 */
    rule: null as InjectionRule | null,
    /** 新建时插到第几位；缺省追加到最后 */
    insertAt: undefined as number | undefined,
    /** 打开已有规则时它的修订号；保存带着它，期间被别人改过或删掉就会被拒绝，不会盖掉或复活 */
    revision: '',
  });

  function openNew(rule: InjectionRule = emptyRule(), insertAt?: number) {
    editor.rule = rule;
    editor.insertAt = insertAt;
    editor.revision = '';
    editor.visible = true;
  }

  async function openEdit(summary: InjectionRuleSummary): Promise<void> {
    const version = await fetchRuleVersion(summary.id);
    if (!version) return;
    editor.rule = version.rule;
    editor.insertAt = undefined;
    editor.revision = version.revision;
    editor.visible = true;
  }

  onBeforeUnmount(stop);

  return {
    pluginId,
    client,
    offline,
    state,
    phase,
    errorMessage,
    refreshing,
    models,
    keys,
    rules,
    templates,
    limits,
    labelContext,
    keyLabel,
    isBusy,
    editor,
    openNew,
    openEdit,
    load,
    start,
    setEnabled,
    setTimezone,
    toggleRule,
    fetchRule,
    saveRule,
    removeRule,
    reorder,
    saveTemplate,
    removeTemplate,
    restoreTemplate,
    resetStats,
    describe,
  };
}

export type InjectionPanel = ReturnType<typeof createInjectionPanel>;
const PANEL_KEY: InjectionKey<InjectionPanel> = Symbol('prompt-injection-panel');

export function provideInjectionPanel(panel: InjectionPanel) {
  provide(PANEL_KEY, panel);
}

export function useInjectionPanel(): InjectionPanel {
  const panel = inject(PANEL_KEY);
  if (!panel) throw new Error('prompt injection panel is not provided');
  return panel;
}
