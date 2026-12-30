import {
  computed,
  inject,
  onBeforeUnmount,
  provide,
  reactive,
  ref,
  watch,
  type InjectionKey,
} from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { t } from '@/i18n';
import { ApiError } from '@/utils/http';
import { proxyChannelsApi } from '@/api/proxyChannels';
import {
  isFailure,
  workbuddyClient,
  type RpcFailure,
  type RpcResult,
  type WorkBuddyAccount,
  type WorkBuddyClient,
  type WorkBuddyLogin,
  type WorkBuddySettings,
  type WorkBuddySite,
  type WorkBuddyState,
} from '@/api/workbuddy';
import {
  DEFAULT_SITE,
  accountRows,
  type ImportSiteChoice,
  failureText,
  importRunSummary,
  importSiteParam,
  normalizeLogin,
  normalizeSettings,
  normalizeState,
  normalizeSyncResult,
  pendingLogins,
  syncMessage,
} from './workbuddyMeta';
import { runImport, type ImportEntry, type ImportRun } from './importSources';

/** 没有登录在等授权时，状态每隔这么久读一次 */
const SLOW_MS = 20_000;
/** 有登录在等授权时的读取间隔 */
const FAST_MS = 3_000;
/** 连着失败这么多次就不再自动读，免得每隔几秒弹一次提示；手动刷新或回到页面还可以再试 */
const MAX_FAILURES = 3;

export type PanelPhase = 'loading' | 'ready' | 'unavailable' | 'error';
export type AddTab = 'login' | 'import';

export interface ChannelOption {
  value: string;
  label: string;
}

export interface WorkBuddyPanelOptions {
  /** 账号变了（登录成功、导入了账号、移除了账号）：嵌在账号管理里用时，页面借此刷新自己的账号列表 */
  onAccountsChanged?: () => void;
  /** 对话框正在跟踪的那次登录成功了：嵌在「新建账号」里用时，页面借此关掉弹窗 */
  onTrackedLoginDone?: () => void;
  /** 模型同步完成（模型管理里「同步模型」）：页面借此刷新自己的模型列表 */
  onModelsSynced?: () => void;
  /**
   * 没有登录在等授权时也隔一阵读一次状态（默认读）。嵌在别的页面里用时可以关掉：
   * 页面自己刷新时再调 load()，只有登录在等授权的那几分钟才轮询。
   */
  idlePolling?: boolean;
}

/**
 * WorkBuddy 的数据与操作：状态读取（页面可见时轮询，有登录在等授权时加快）、账号的刷新 / 检查 / 登记 / 移除、
 * 登录与导入、模型同步、设置保存。没有草稿：每个操作立刻调 RPC，成功后重新读状态。
 * 在账号管理（登录、导入、账号行的操作）和模型管理（同步与设置）里各建一份，用 provideWorkBuddyPanel 交给下面的组件。
 * 状态的后台读取不弹全局提示（插件没装、没启动都是正常情况，由 phase 表示）；用户点的操作失败时才提示。
 * 不记录、不缓存任何请求或响应的内容；粘贴的凭证只在导入页的内存里，导入后清掉。
 */
export function createWorkBuddyPanel(pluginId: string, options: WorkBuddyPanelOptions = {}) {
  const client: WorkBuddyClient = workbuddyClient(pluginId);
  const state = ref<WorkBuddyState | null>(null);
  const phase = ref<PanelPhase>('loading');
  const errorMessage = ref('');
  const refreshing = ref(false);
  /** 已经读到过状态之后连不上插件（多半是正在重载）：页面上的内容都留着，只在顶上提示 */
  const offline = ref(false);
  const busy = reactive(new Set<string>());
  /** 倒计时和相对时间用的时钟：有登录在等授权时每秒走一次，否则每 30 秒 */
  const now = ref(Date.now());

  let pollTimer: ReturnType<typeof setTimeout> | undefined;
  let clockTimer: ReturnType<typeof setInterval> | undefined;
  let stopped = true;
  let loading = false;
  /** 读取进行中又有人要读：这一次读完再读一次，免得操作之后读到操作之前的状态 */
  let again = false;
  let failureStreak = 0;

  /** 账号变了：通知页面重读账号列表。页面卸载之后（还在进行的操作收尾时）不再通知，免得在别的页面上重读、弹提示 */
  function notifyAccountsChanged() {
    if (!stopped) options.onAccountsChanged?.();
  }

  const accounts = computed(() => state.value?.accounts ?? []);
  const logins = computed(() => state.value?.logins ?? []);
  const rows = computed(() => accountRows(accounts.value, now.value));

  /* ---------- 添加账号对话框与它正在跟踪的登录 ---------- */

  const dialog = reactive({
    visible: false,
    tab: 'login' as AddTab,
    site: DEFAULT_SITE as WorkBuddySite,
    /** 对话框正在跟踪的登录；空表示还没开始 */
    loginId: '',
    /** 最近一次从 login.start / login.check 拿到的登录：状态里还没有它（或已经没有了）时用它显示 */
    last: null as WorkBuddyLogin | null,
  });
  /** 这次会话里见过它在等授权的登录；只有这样的登录结束了才提示（刷新页面不会重放旧登录的提示） */
  const watching = new Set<string>();
  const finished = new Set<string>();

  const trackedLogin = computed<WorkBuddyLogin | null>(() => {
    if (!dialog.loginId) return null;
    const found = logins.value.find((login) => login.loginId === dialog.loginId);
    if (found) return found;
    const last = dialog.last;
    // 状态里已经没有它了（插件过一阵会把结束的登录清掉）：留着的那份还写着「等待授权」，它其实早就结束了，
    // 不能再当成在等——否则一直轮询，登录页永远停在「等待授权」
    if (last && last.status === 'pending' && finished.has(last.loginId)) {
      return { ...last, status: 'expired', authUrl: '', message: t('登录已经结束，请重新开始') };
    }
    return last;
  });
  const pending = computed(() => pendingLogins(logins.value));
  /** 在等授权、而且没有被打开着的对话框展示的登录：列在账号上方，可以继续或取消 */
  const detached = computed(() =>
    pending.value.filter((login) => !(dialog.visible && dialog.loginId === login.loginId)),
  );
  const hasPending = computed(
    () => pending.value.length > 0 || trackedLogin.value?.status === 'pending',
  );

  /* ---------- 时钟与轮询 ---------- */

  function restartClock() {
    clearInterval(clockTimer);
    if (stopped) return;
    clockTimer = setInterval(
      () => {
        now.value = Date.now();
      },
      hasPending.value ? 1000 : 30_000,
    );
  }

  function schedule() {
    clearTimeout(pollTimer);
    pollTimer = undefined;
    if (stopped || document.hidden) return;
    if (!hasPending.value && options.idlePolling === false) return;
    pollTimer = setTimeout(
      async () => {
        pollTimer = undefined;
        if (phase.value === 'ready' && failureStreak < MAX_FAILURES) await load();
        schedule();
      },
      hasPending.value ? FAST_MS : SLOW_MS,
    );
  }

  function onVisibility() {
    if (document.hidden) {
      clearTimeout(pollTimer);
      pollTimer = undefined;
      return;
    }
    now.value = Date.now();
    if (phase.value === 'ready') void load();
    schedule();
  }

  watch(hasPending, () => {
    restartClock();
    schedule();
  });

  /* ---------- 读取 ---------- */

  function describe(error: unknown): string {
    return error instanceof ApiError ? error.message : t('服务暂时不可用');
  }

  /** 把新读到的登录和上一次对比：结束了的登录提示一下，消失了的登录在对话框里标成已结束 */
  function observeLogins(next: WorkBuddyLogin[]) {
    for (const login of next) {
      if (login.status === 'pending') {
        watching.add(login.loginId);
        continue;
      }
      // 对话框跟踪的登录结束了：把结束后的这一份留下。插件过一阵会把结束的登录清掉，到时候对话框显示的就是它，
      // 而不是 login.start 时拿到的那份「等待授权」
      if (dialog.loginId === login.loginId) dialog.last = login;
      if (!watching.has(login.loginId) || finished.has(login.loginId)) continue;
      finished.add(login.loginId);
      void loginEnded(login);
    }
    for (const id of watching) {
      if (finished.has(id) || next.some((login) => login.loginId === id)) continue;
      finished.add(id);
      if (dialog.loginId === id && dialog.last && dialog.last.status === 'pending') {
        dialog.last = {
          ...dialog.last,
          status: 'expired',
          authUrl: '',
          message: t('登录已经结束，请重新开始'),
        };
      }
    }
  }

  /** 一次登录结束了（调用时状态已经是新读的）：成功就提示并收起对话框，失败或过期就说明原因 */
  async function loginEnded(login: WorkBuddyLogin) {
    const tracked = dialog.loginId === login.loginId;
    if (login.status === 'done') {
      const account = state.value?.accounts.find((item) => item.accountId === login.accountId);
      ElMessage.success(
        account
          ? t('已添加账号「{p0}」', { p0: account.nickname || account.accountId })
          : t('登录完成，账号已添加'),
      );
      notifyAccountsChanged();
      if (tracked) {
        // 对话框正显示这次登录才让页面收起它；表单已经关了、或者换去了别的表单（编辑账号、别的类型）时
        // 只清掉跟踪，不动页面上正在填的东西
        const shown = dialog.visible;
        closeAdd(true);
        if (shown && !stopped) options.onTrackedLoginDone?.();
      }
      return;
    }
    // 对话框开着就在里面显示原因；关着的时候用提示告诉管理员，免得登录悄悄失败了没人知道
    if (!(tracked && dialog.visible) && login.status !== 'cancelled') {
      ElMessage.warning(login.message || t('登录没有完成'));
    }
  }

  async function load(initial = false): Promise<void> {
    // 离开页面之后不再读：卸载时还在进行的操作收尾时也会来调这里
    if (stopped) return;
    if (loading) {
      again = true;
      return;
    }
    loading = true;
    if (initial) phase.value = 'loading';
    else refreshing.value = true;
    try {
      // 后台读取：失败（插件没装、没启动、正在重载）由下面按状态处理，不弹全局提示
      const result = await client.panelState({ silent: true });
      if (isFailure(result)) {
        failureStreak += 1;
        if (!state.value) {
          errorMessage.value = failureText(result);
          phase.value = 'error';
        } else {
          offline.value = true;
        }
        return;
      }
      const next = normalizeState(result);
      // 先校准时钟再换状态：刚发生的事（刚核对的余额、刚刷新的令牌）才不会被写成「将来」
      now.value = Date.now();
      state.value = next;
      observeLogins(next.logins);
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
        // 页面上已经有内容时不能整页换成「没有在运行」：那会把打开着的对话框连同里面的内容一起卸掉
        if (state.value) offline.value = true;
        else phase.value = 'unavailable';
      } else if (!state.value || initial) {
        errorMessage.value = describe(error);
        phase.value = 'error';
      } else {
        offline.value = true;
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

  function start() {
    stopped = false;
    document.addEventListener('visibilitychange', onVisibility);
    void load(true);
    schedule();
    restartClock();
  }

  function stop() {
    stopped = true;
    document.removeEventListener('visibilitychange', onVisibility);
    clearTimeout(pollTimer);
    pollTimer = undefined;
    clearInterval(clockTimer);
  }

  onBeforeUnmount(stop);

  /**
   * 第一次读状态时插件还没起来（正在重载）、或读取出错，phase 就停在 unavailable / error：页面确定宿主里有 WorkBuddy 账号时
   * 在自己刷新的时候再试一次。已经读到过状态就什么都不做。
   */
  async function probe(): Promise<void> {
    if (stopped || phase.value === 'ready' || phase.value === 'loading') return;
    await load(true);
  }

  /* ---------- 操作的公共部分 ---------- */

  function isBusy(key: string) {
    return busy.has(key);
  }

  function isAccountBusy(accountId: string) {
    const prefix = `account:${accountId}:`;
    for (const key of busy) if (key.startsWith(prefix)) return true;
    return false;
  }

  async function guarded<T>(key: string, action: () => Promise<T>): Promise<T | null> {
    if (busy.has(key)) return null;
    busy.add(key);
    try {
      return await action();
    } catch (error) {
      // 经 HTTP 失败的请求，全局拦截器已经提示过；插件返回了读不懂的内容这类不是 HTTP 错误，要自己说；
      // 其它意料之外的错误也不能悄无声息地吞掉
      if (!(error instanceof ApiError)) ElMessage.error(t('操作失败'));
      else if (error.status === undefined) ElMessage.error(error.message);
      return null;
    } finally {
      busy.delete(key);
    }
  }

  function fail(failure: RpcFailure) {
    ElMessage.error(failureText(failure));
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

  const confirm = (message: string, title: string, button: string) =>
    ElMessageBox.confirm(message, title, {
      type: 'warning',
      confirmButtonText: button,
      cancelButtonText: t('取消'),
    })
      .then(() => true)
      .catch(() => false);

  /* ---------- 账号 ---------- */

  function nameOf(account: Pick<WorkBuddyAccount, 'nickname' | 'accountId'>) {
    return account.nickname || account.accountId;
  }

  async function refreshAccount(account: WorkBuddyAccount): Promise<boolean> {
    const result = await guarded(`account:${account.accountId}:refresh`, () =>
      client.accountRefresh(account.accountId),
    );
    const done = await settle(result, t('令牌已刷新'));
    // 刷新成功时插件会把因登录失效被宿主停用的账号重新启用：账号管理的表格要重新读
    if (done) notifyAccountsChanged();
    return done;
  }

  async function checkAccount(account: WorkBuddyAccount): Promise<boolean> {
    const result = await guarded(`account:${account.accountId}:check`, () =>
      client.accountCheck(account.accountId),
    );
    const done = await settle(result, t('已检查'));
    if (done) notifyAccountsChanged();
    return done;
  }

  async function registerAccount(account: WorkBuddyAccount): Promise<boolean> {
    const result = await guarded(`account:${account.accountId}:register`, () =>
      client.accountRegister(account.accountId),
    );
    const done = await settle(result, t('已登记到宿主'));
    // 宿主里多了一个账号：账号管理的表格要重新读（行菜单和顶部提示里的「重新登记」都走这里）
    if (done) notifyAccountsChanged();
    return done;
  }

  /**
   * 移除账号：插件里的凭证和宿主里的账号一起删（账号管理里点「删除」走这里，确认由那一页自己问）。
   * 只删宿主里的账号会把凭证留在插件的数据目录里，页面上又看不到它，所以 WorkBuddy 的账号不走宿主自己的删除。
   */
  async function removeAccount(
    account: Pick<WorkBuddyAccount, 'accountId' | 'nickname'>,
  ): Promise<boolean> {
    const result = await guarded(`account:${account.accountId}:remove`, () =>
      client.accountRemove(account.accountId, false),
    );
    const done = await settle(result, t('已移除账号「{p0}」', { p0: nameOf(account) }));
    // 失败也重读：宿主里的账号可能已经删掉了，只是插件里的凭证文件没删成，表格不能还留着这一行
    if (result) notifyAccountsChanged();
    return done;
  }

  /* ---------- 登录 ---------- */

  function rememberLogin(login: WorkBuddyLogin) {
    dialog.last = login;
    const current = state.value;
    if (!current) return;
    const rest = current.logins.filter((item) => item.loginId !== login.loginId);
    current.logins = [login, ...rest];
    if (login.status === 'pending') watching.add(login.loginId);
  }

  function openAdd(options: { tab?: AddTab; site?: WorkBuddySite; loginId?: string } = {}) {
    dialog.tab = options.tab ?? 'login';
    if (options.site) dialog.site = options.site;
    if (options.loginId) {
      dialog.loginId = options.loginId;
      dialog.last = logins.value.find((login) => login.loginId === options.loginId) ?? null;
    } else if (trackedLogin.value?.status !== 'pending') {
      // 上一次登录已经结束：这次从选站点开始
      dialog.loginId = '';
      dialog.last = null;
    }
    dialog.visible = true;
  }

  /**
   * 关闭对话框不会取消还在等授权的登录（可能正在另一个标签页里登录）；它会列在账号上方。
   * 导入进行中不关：导入页被卸掉之后，导入的结果（失败、没发出去的、被跳过的）就没有地方显示了。
   */
  function closeAdd(reset = false) {
    if (busy.has('import')) return;
    dialog.visible = false;
    if (reset || trackedLogin.value?.status !== 'pending') {
      dialog.loginId = '';
      dialog.last = null;
    }
  }

  async function startLogin(site: WorkBuddySite): Promise<boolean> {
    const result = await guarded('login:start', () => client.loginStart(site));
    if (!result) return false;
    if (isFailure(result)) {
      fail(result);
      await load();
      return false;
    }
    const login = normalizeLogin(result.login);
    if (!login) {
      ElMessage.error(t('插件返回的内容无法识别'));
      return false;
    }
    dialog.site = site;
    dialog.loginId = login.loginId;
    rememberLogin(login);
    return true;
  }

  async function checkLogin(loginId: string): Promise<boolean> {
    const result = await guarded(`login:${loginId}:check`, () => client.loginCheck(loginId));
    if (!result) return false;
    if (isFailure(result)) {
      fail(result);
      await load();
      return false;
    }
    const login = normalizeLogin(result.login);
    if (login) {
      rememberLogin(login);
      // 立刻得到的结果也走结束处理，不用等下一轮轮询；先读新账号列表，提示里才有昵称
      if (login.status !== 'pending' && !finished.has(login.loginId)) {
        finished.add(login.loginId);
        await load();
        await loginEnded(login);
        return true;
      }
    }
    await load();
    return true;
  }

  async function cancelLogin(loginId: string): Promise<boolean> {
    const result = await guarded(`login:${loginId}:cancel`, () => client.loginCancel(loginId));
    if (!result) return false;
    if (isFailure(result)) {
      fail(result);
      await load();
      return false;
    }
    finished.add(loginId);
    if (dialog.loginId === loginId) {
      dialog.loginId = '';
      dialog.last = null;
    }
    ElMessage.success(t('已取消登录'));
    await load();
    return true;
  }

  /* ---------- 导入 ---------- */

  /** 正在导入时已经处理了几个、一共几个；不在导入时都是 0 */
  const importProgress = reactive({ done: 0, total: 0 });

  /**
   * 把分好的批一批一批发给插件（宿主对一次面板命令有 64 KiB 的上限，所以文件、压缩包、粘贴的内容都要分批）。
   * 某一批整个失败就停下，已导入的保留，没发的数目和原因在返回值里交给导入页显示，不弹提示。
   * 同时只会有一次导入；已经有一次在进行时返回 null。
   */
  async function importBatches(
    batches: ImportEntry[][],
    site: ImportSiteChoice,
  ): Promise<ImportRun | null> {
    if (busy.has('import')) return null;
    busy.add('import');
    importProgress.done = 0;
    importProgress.total = batches.reduce((sum, batch) => sum + batch.length, 0);
    try {
      const run = await runImport(
        batches,
        (text, siteParam) => client.accountImport(text, siteParam),
        importSiteParam(site),
        (done, total) => {
          importProgress.done = done;
          importProgress.total = total;
        },
      );
      if (run.imported.length > 0) {
        ElMessage.success(importRunSummary(run.imported.length, run.skipped.length));
        notifyAccountsChanged();
      }
      await load();
      return run;
    } finally {
      busy.delete('import');
      importProgress.done = 0;
      importProgress.total = 0;
    }
  }

  /* ---------- 模型同步 ---------- */

  async function syncModels(force = false): Promise<boolean> {
    const result = await guarded('sync', () => client.modelsSync(force));
    if (!result) return false;
    if (isFailure(result)) {
      fail(result);
      await load();
      return false;
    }
    ElMessage.success(syncMessage(normalizeSyncResult(result)));
    if (!stopped) options.onModelsSynced?.();
    await load();
    return true;
  }

  /** 忽略「已提供」清单，把上游当前的全部模型重新登记一遍 */
  async function resyncAll(): Promise<boolean> {
    const confirmed = await confirm(
      t(
        '重新登记上游当前的全部模型？你删除过的模型会回来，改过的名称和图标会被覆盖；已有模型的启用状态不变。',
      ),
      t('重新登记全部'),
      t('重新登记'),
    );
    return confirmed ? syncModels(true) : false;
  }

  /* ---------- 设置 ---------- */

  /** 保存设置；失败（ok:false）把原因交给表单（field 落到表单项上），不弹提示 */
  async function saveSettings(value: WorkBuddySettings): Promise<{ ok: true } | RpcFailure | null> {
    const result = await guarded('settings', () => client.settingsSave(value));
    if (!result) return null;
    if (isFailure(result)) return result;
    // 插件应当把保存后的设置一并返回；没带回来就用刚提交的，页面不会退回默认值
    const saved = result.settings && typeof result.settings === 'object' ? result.settings : value;
    if (state.value) state.value.settings = normalizeSettings(saved);
    ElMessage.success(t('已保存'));
    void load();
    return { ok: true };
  }

  /** 代理通道：设置里选「登录用的出口代理」时才去读，读不到就只能手填 ID */
  const channels = ref<ChannelOption[]>([]);
  let channelsLoaded = false;
  async function loadChannels(): Promise<void> {
    if (channelsLoaded) return;
    channelsLoaded = true;
    try {
      const catalog = await proxyChannelsApi.catalog();
      channels.value = catalog.channels.map((channel) => ({
        value: channel.channelId,
        label: channel.enabled ? channel.name : `${channel.name} (${t('已停用')})`,
      }));
    } catch {
      channels.value = [];
    }
  }

  return {
    pluginId,
    client,
    state,
    phase,
    errorMessage,
    refreshing,
    offline,
    now,
    accounts,
    rows,
    logins,
    pending,
    detached,
    hasPending,
    dialog,
    trackedLogin,
    channels,
    isBusy,
    isAccountBusy,
    describe,
    load,
    probe,
    start,
    stop,
    openAdd,
    closeAdd,
    startLogin,
    checkLogin,
    cancelLogin,
    importProgress,
    importBatches,
    refreshAccount,
    checkAccount,
    registerAccount,
    removeAccount,
    syncModels,
    resyncAll,
    saveSettings,
    loadChannels,
  };
}

export type WorkBuddyPanel = ReturnType<typeof createWorkBuddyPanel>;
const PANEL_KEY: InjectionKey<WorkBuddyPanel> = Symbol('workbuddy-panel');

export function provideWorkBuddyPanel(panel: WorkBuddyPanel) {
  provide(PANEL_KEY, panel);
}

export function useWorkBuddyPanel(): WorkBuddyPanel {
  const panel = inject(PANEL_KEY);
  if (!panel) throw new Error('workbuddy panel is not provided');
  return panel;
}

/** 没有提供时返回 null：账号管理里的通用弹窗不一定都在带 WorkBuddy 的页面里用，没有就当作没有这个功能 */
export function useWorkBuddyPanelOptional(): WorkBuddyPanel | null {
  return inject(PANEL_KEY, null);
}
