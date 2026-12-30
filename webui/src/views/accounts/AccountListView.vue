<script setup lang="ts">
  import { t } from '@/i18n';
  /**
   * 上游账号管理。
   *
   * 覆盖 /admin/accounts 全部能力：
   * - 列表 / 新增 / 编辑 / 删除
   * - 启用/停用、挂起/恢复（reset）
   * - 批量 JSON 导入（支持 upsert）
   * - WorkBuddy（插件提供的账号类型）：新建时浏览器登录、批量导入里导入凭证、表格里显示令牌与积分状态、
   *   行内刷新令牌 / 查询积分 / 重新登记 / 重新登录、删除时连同插件里的凭证一起删（插件没运行时这些入口都不出现）
   * - 号源分级：「号源级别」列、按号池筛选、勾选账号后批量设为号池
   *
   * 各对话框已抽离至 ./components/（AccountFormDialog / ImportDialog /
   * TestDetailDialog），本组件只保留列表与调度逻辑。
   * 账号池分级熔断策略与停用账号定期复检已统一迁移至系统设置页（views/settings）。
   */
  import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import {
    CreditCard,
    MoreFilled,
    Paperclip,
    Plus,
    Refresh,
    Search,
    VideoPlay,
  } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import MetricsPanel, { type MetricPanelItem } from '@/components/MetricsPanel.vue';
  import AppIcon from './components/AppIcon.vue';
  import ProviderBadge from './components/ProviderBadge.vue';
  import QuotaCell from './components/QuotaCell.vue';
  import AccountTestPopover from './components/AccountTestPopover.vue';
  import AccountFormDialog from './components/AccountFormDialog.vue';
  import ImportDialog from './components/ImportDialog.vue';
  import TestDetailDialog from './components/TestDetailDialog.vue';
  import BatchTestResultDialog from './components/BatchTestResultDialog.vue';
  import BulkTestDialog from './components/BulkTestDialog.vue';
  import BulkTestProgress from './components/BulkTestProgress.vue';
  import {
    failedItem,
    inactiveKind,
    pickScope,
    skippedItem,
    type BulkTestScope,
  } from './bulkTest';
  import { useBulkAccountTest, type BulkTestRunOptions } from './useBulkTest';
  import ChatGptOAuthDialog from './components/ChatGptOAuthDialog.vue';
  import SetSourceTierDialog from './components/SetSourceTierDialog.vue';
  import WorkBuddyNotices from '@/components/workbuddy/WorkBuddyNotices.vue';
  import WorkBuddyQuotaCell from '@/components/workbuddy/WorkBuddyQuotaCell.vue';
  import WorkBuddyRowNote from '@/components/workbuddy/WorkBuddyRowNote.vue';
  import WorkBuddyStatusNote from '@/components/workbuddy/WorkBuddyStatusNote.vue';
  import {
    createWorkBuddyPanel,
    provideWorkBuddyPanel,
  } from '@/components/workbuddy/useWorkBuddy';
  import type { AccountTypeKey } from './components/account-form/accountTypes';
  import { accountsApi } from '@/api';
  import { sourceTiersApi, type SourceTierPlacements } from '@/api/sourceTiers';
  import {
    NO_TIER_FILTER,
    matchesTierFilter,
    placedHint,
    placedLabel,
    placementVendorCount,
    placementsByAccount,
    tierFilterOptions,
  } from '@/views/settings/components/source-tiers/tierStatusMeta';
  import { ApiError } from '@/utils/http';
  import type {
    Account,
    TestAccountItem,
    TestModelOption,
    TestModelOptionsResult,
    TestAccountsResult,
    OpenAiQuotaResponse,
  } from '@/types/api';
  import { formatDateTime, formatNumber, shorten } from '@/utils/format';
  import { isCodexAccount, isCustomOpenAiCompatibleProvider, normalized, statusOf } from './utils';

  /* ============= 列表 ============= */

  const loading = ref(false);
  const accounts = ref<Account[]>([]);
  const keyword = ref('');
  const statusFilter = ref<'all' | 'active' | 'abnormal'>('all');
  const clearingAccounts = ref(false);
  const tierFilter = ref('');
  const hasFilter = computed(() =>
    Boolean(keyword.value.trim() || statusFilter.value !== 'all' || tierFilter.value),
  );

  /* ============= 号源分级 ============= */

  // 账号所在的号池；没有配置号源分级的部署读到空表（或读取失败），这时不显示相关的列和筛选
  const placements = ref<SourceTierPlacements | null>(null);
  const placementIndex = computed(() => placementsByAccount(placements.value));
  const tierOptions = computed(() => tierFilterOptions(placements.value));
  const showTiers = computed(() => !!placements.value?.accounts.length);
  const tiersWithVendor = computed(() => placementVendorCount(placements.value) > 1);
  const selection = ref<Account[]>([]);
  const setTierVisible = ref(false);

  async function loadPlacements() {
    try {
      placements.value = await sourceTiersApi.placements();
    } catch {
      // 号源级别只是附加信息：读不到就不显示，账号列表照常工作
      placements.value = null;
    }
    // 筛选的号池已经没有账号（或整个号源分级都没了）时，不能让列表停在一个选不到的筛选上
    const filter = tierFilter.value;
    if (
      filter &&
      (!showTiers.value ||
        (filter !== NO_TIER_FILTER && !tierOptions.value.some((option) => option.value === filter)))
    ) {
      tierFilter.value = '';
    }
  }

  function onTiersSaved() {
    void loadPlacements();
  }

  const visibleAccounts = computed(() => {
    const q = keyword.value.trim().toLowerCase();
    return accounts.value.filter((account) => {
      const available = account.enabled && !account.suspendedAt && !account.quotaExhaustedAt;
      if (statusFilter.value === 'active' && !available) return false;
      if (statusFilter.value === 'abnormal' && available) return false;
      if (!matchesTierFilter(placementIndex.value.get(account.accountId), tierFilter.value)) {
        return false;
      }
      if (!q) return true;
      return (
        account.accountId.toLowerCase().includes(q) ||
        (account.email ?? '').toLowerCase().includes(q) ||
        (account.region ?? '').toLowerCase().includes(q) ||
        (account.provider ?? '').toLowerCase().includes(q) ||
        (account.baseUrl ?? '').toLowerCase().includes(q)
      );
    });
  });

  const summary = computed(() => {
    const total = accounts.value.length;
    const active = accounts.value.filter(
      (a) => a.enabled && !a.suspendedAt && !a.quotaExhaustedAt,
    ).length;
    const abnormal = accounts.value.filter(
      (a) => a.suspendedAt || a.quotaExhaustedAt || !a.enabled,
    ).length;

    const totalRequests = accounts.value.reduce((sum, a) => sum + (a.requestCount || 0), 0);
    const totalErrors = accounts.value.reduce((sum, a) => sum + (a.errorCount || 0), 0);
    return {
      total,
      active,
      abnormal,
      totalRequests,
      totalErrors,
    };
  });

  const accountMetrics = computed<MetricPanelItem[]>(() => [
    {
      get label() {
        return t('总账号数');
      },
      value: summary.value.total,
      tone: 'primary',
    },
    {
      get label() {
        return t('正常运行');
      },
      value: summary.value.active,
      tone: 'success',
      valueTone: 'success',
    },
    {
      get label() {
        return t('异常 / 停用');
      },
      value: summary.value.abnormal,
      tone: 'danger',
      valueTone: summary.value.abnormal > 0 ? 'danger' : undefined,
    },
    {
      get label() {
        return t('累计请求 / 错误');
      },
      value: formatNumber(summary.value.totalRequests),
      unit: `/ ${formatNumber(summary.value.totalErrors)}`,
      tone: 'accent',
    },
  ]);

  const openAiQuotas = ref<
    Record<string, { loading: boolean; error?: string; data?: OpenAiQuotaResponse }>
  >({});
  let accountDataGeneration = 0;

  // isCodexAccount 已收敛至 ./utils

  async function fetchOpenAiQuota(
    accountId: string,
    force = false,
    generation = accountDataGeneration,
  ) {
    if (!force && openAiQuotas.value[accountId]?.data) return;

    openAiQuotas.value[accountId] = { loading: true };
    try {
      const res = await accountsApi.openAiQuota(accountId);
      if (generation !== accountDataGeneration) return;
      openAiQuotas.value[accountId] = { loading: false, data: res };
    } catch (err) {
      if (generation !== accountDataGeneration) return;
      const msg = err instanceof ApiError ? err.message : String(err);
      openAiQuotas.value[accountId] = { loading: false, error: msg };
    }
  }

  function loadOpenAiQuotas(generation = accountDataGeneration) {
    accounts.value.forEach((account) => {
      if (isCodexAccount(account)) {
        fetchOpenAiQuota(account.accountId, false, generation);
      }
    });
  }

  async function loadAccounts(loadQuotas = true) {
    const generation = ++accountDataGeneration;
    loading.value = true;
    try {
      const nextAccounts = await accountsApi.list();
      if (generation !== accountDataGeneration) return;
      accounts.value = nextAccounts;
      if (workbuddy.phase.value === 'ready') void workbuddy.load();
      // 宿主里有 WorkBuddy 的账号、插件的状态却没读到过（刚好赶上插件在重载）：这次刷新时再试一次
      else if (nextAccounts.some(hasWorkBuddyBaseUrl)) void workbuddy.probe();
      void loadPlacements();
      if (loadQuotas) loadOpenAiQuotas(generation);
    } catch (err) {
      if (generation !== accountDataGeneration) return;
      const message = err instanceof ApiError ? err.message : t('服务暂时不可用');
      ElMessage.error(t('账号列表加载失败：{p0}', { p0: message }));
    } finally {
      if (generation === accountDataGeneration) loading.value = false;
    }
  }

  /* ============= 新建 / 编辑 ============= */
  // 表单、校验与提交逻辑已迁移至 components/AccountFormDialog.vue

  const formVisible = ref(false);
  const formMode = ref<'create' | 'edit'>('create');
  const editingAccount = ref<Account | null>(null);

  /** 新建账号的弹窗一打开就选好的类型（WorkBuddy 账号需要重新登录时） */
  const createInitialType = ref<AccountTypeKey | undefined>(undefined);

  function openCreate(type?: AccountTypeKey) {
    formMode.value = 'create';
    editingAccount.value = null;
    createInitialType.value = type;
    formVisible.value = true;
  }

  function openEdit(row: Account) {
    formMode.value = 'edit';
    editingAccount.value = row;
    formVisible.value = true;
  }

  /* ============= WorkBuddy（插件） ============= */
  // WorkBuddy 的账号是宿主里的普通账号，真正的凭证只在 WorkBuddy 插件里：这里读插件的状态来显示令牌和积分、
  // 提供登录与导入。插件没装或没运行（读不到状态）时这些入口都不出现，页面和以前完全一样。

  let reloadTimer: ReturnType<typeof setTimeout> | undefined;
  let leaving = false;

  /** 账号刚被插件添加 / 导入 / 移除：马上读一次，宿主里的登记可能晚几秒，几秒后再读一次 */
  function loadAccountsSoon() {
    if (leaving) return;
    void loadAccounts();
    clearTimeout(reloadTimer);
    reloadTimer = setTimeout(() => {
      if (!leaving) void loadAccounts();
    }, 4000);
  }
  onBeforeUnmount(() => {
    leaving = true;
    clearTimeout(reloadTimer);
  });

  const workbuddy = createWorkBuddyPanel('workbuddy', {
    // 没有登录在等授权时不轮询：状态随账号列表一起刷新
    idlePolling: false,
    onAccountsChanged: loadAccountsSoon,
    onTrackedLoginDone: () => {
      formVisible.value = false;
    },
  });
  provideWorkBuddyPanel(workbuddy);

  const workbuddyById = computed(
    () => new Map(workbuddy.rows.value.map((row) => [row.accountId, row] as const)),
  );

  /** Base URL 指向 WorkBuddy 插件（plugin://workbuddy/…）：宿主里有这样的账号，就说明插件应该在运行 */
  function hasWorkBuddyBaseUrl(account: Account) {
    return (account.baseUrl ?? '').toLowerCase().startsWith('plugin://workbuddy/');
  }

  /**
   * 这个宿主账号是不是 WorkBuddy 插件建的：厂商名和 Base URL 都对得上（插件移除账号时也按这两条认，认不出的它不动）。
   * 插件没在运行时都不是。插件的状态里账号最多列 100 个，所以不能用「插件里有这一行」来判断。
   */
  function isWorkBuddyAccount(account: Account) {
    if (workbuddy.phase.value !== 'ready') return false;
    const vendor = (workbuddy.state.value?.vendor.name ?? '').toLowerCase();
    if (!vendor || (account.provider ?? '').toLowerCase() !== vendor) return false;
    return (account.baseUrl ?? '')
      .toLowerCase()
      .startsWith(`plugin://workbuddy/${account.accountId.toLowerCase()}/`);
  }

  /** 这个宿主账号在 WorkBuddy 插件里的那一行；不是 WorkBuddy 的账号、插件没在运行、或排在插件列出的范围之外时是 null */
  function workbuddyRow(account: Account) {
    if (!isWorkBuddyAccount(account)) return null;
    return workbuddyById.value.get(account.accountId) ?? null;
  }

  function workbuddyAccountOf(accountId: string) {
    return workbuddy.accounts.value.find((account) => account.accountId === accountId);
  }

  async function runWorkBuddyCommand(command: string, row: Account) {
    const account = workbuddyAccountOf(row.accountId);
    if (command === 'wb-relogin') {
      // 登回同一个站点：国际站的账号默认选国内站，登上去的是另一个账号，原来那个还是要重新登录
      if (account) workbuddy.dialog.site = account.site;
      openCreate('workbuddy');
    } else if (account && command === 'wb-refresh') {
      await workbuddy.refreshAccount(account);
    } else if (account && command === 'wb-check') {
      await workbuddy.checkAccount(account);
    } else if (account && command === 'wb-register') {
      await workbuddy.registerAccount(account);
    }
  }

  const chatGptOAuthVisible = ref(false);
  const chatGptOAuthAccountId = ref<string | null>(null);

  function openChatGptOAuth(accountId: string) {
    chatGptOAuthAccountId.value = accountId;
    chatGptOAuthVisible.value = true;
  }

  /* ============= 启停 / 挂起 / 重置 / 删除 ============= */

  async function toggleEnabled(row: Account) {
    await accountsApi.update(row.accountId, { enabled: !row.enabled });
    ElMessage.success(row.enabled ? t('已停用') : t('已启用'));
    await loadAccounts();
  }

  async function suspend(row: Account) {
    const result = await ElMessageBox.prompt(
      t('请输入挂起原因（如 RATE_LIMITED）'),
      t('挂起账号'),
      {
        get confirmButtonText() {
          return t('挂起');
        },
        get cancelButtonText() {
          return t('取消');
        },
        inputPlaceholder: 'TEMPORARILY_SUSPENDED',
      },
    ).catch(() => null);
    if (!result) return;
    await accountsApi.suspend(row.accountId, {
      reason: result.value || 'TEMPORARILY_SUSPENDED',
      get message() {
        return t('由控制台手动挂起');
      },
    });
    ElMessage.success(t('已挂起'));
    await loadAccounts();
  }

  async function resetAccount(row: Account) {
    await ElMessageBox.confirm(
      t('确认重置账号 {p0} 状态？', { p0: row.accountId }),
      t('确认操作'),
      {
        get confirmButtonText() {
          return t('重置');
        },
        get cancelButtonText() {
          return t('取消');
        },
        type: 'warning',
      },
    ).catch(() => Promise.reject(new Error('cancel')));
    await accountsApi.reset(row.accountId);
    ElMessage.success(t('已重置'));
    await loadAccounts();
  }

  async function removeAccount(row: Account) {
    if (isWorkBuddyAccount(row)) {
      // WorkBuddy 的账号不走宿主自己的删除：只删宿主里的账号会把凭证留在插件里，而页面上又看不到它。
      // 插件的状态里没有这一行（账号太多、排在列出的范围之外）的也一样走插件
      const name = workbuddyRow(row)?.title || row.email || row.accountId;
      await ElMessageBox.confirm(
        t('确认删除 WorkBuddy 账号 {p0}？插件里的凭证和宿主里的账号都会删除，操作不可恢复。', {
          p0: name,
        }),
        t('危险操作'),
        {
          get confirmButtonText() {
            return t('删除');
          },
          get cancelButtonText() {
            return t('取消');
          },
          type: 'error',
        },
      ).catch(() => Promise.reject(new Error('cancel')));
      // 成功失败表格都会重新读（onAccountsChanged）：失败时宿主里的账号可能已经删掉了
      await workbuddy.removeAccount({ accountId: row.accountId, nickname: name });
      return;
    }
    await ElMessageBox.confirm(
      t('确认删除账号 {p0}？操作不可恢复。', { p0: row.accountId }),
      t('危险操作'),
      {
        get confirmButtonText() {
          return t('删除');
        },
        get cancelButtonText() {
          return t('取消');
        },
        type: 'error',
      },
    ).catch(() => Promise.reject(new Error('cancel')));
    await accountsApi.remove(row.accountId);
    ElMessage.success(t('已删除'));
    await loadAccounts();
  }

  async function clearAllAccounts() {
    if (accounts.value.length === 0) {
      ElMessage.info(t('当前没有账号可清空'));
      return;
    }
    const confirmed = await ElMessageBox.confirm(
      t('确认清空全部 {p0} 个账号？该操作不可恢复。', { p0: accounts.value.length }),
      t('清空全部账号'),
      {
        get confirmButtonText() {
          return t('清空全部');
        },
        get cancelButtonText() {
          return t('取消');
        },
        type: 'error',
      },
    )
      .then(() => true)
      .catch(() => false);
    if (!confirmed) return;

    clearingAccounts.value = true;
    try {
      const result = await accountsApi.clearAll();
      latestTestResults.value = {};
      testDetail.value = null;
      ElMessage.success(t('已清空 {p0} 个账号', { p0: result.deleted }));
      await loadAccounts();
    } catch (err) {
      if (err instanceof ApiError) ElMessage.error(err.message);
    } finally {
      clearingAccounts.value = false;
    }
  }

  /* ============= 账号连通测试 ============= */

  const testingAccountId = ref<string | null>(null);
  const testDetailVisible = ref(false);
  const testDetail = ref<TestAccountItem | null>(null);
  const latestTestResults = ref<Record<string, TestAccountItem>>({});
  const testModelByAccount = reactive<Record<string, string>>({});
  const fallbackOpenAiStyleTestModels: TestModelOption[] = [
    { label: 'auto (gpt-5.5)', value: 'auto' },
    { label: 'gpt-5.5', value: 'gpt-5.5' },
    { label: 'gpt-5.4', value: 'gpt-5.4' },
    { label: 'gpt-5.4-nano', value: 'gpt-5.4-nano' },
    { label: 'gpt-5.4-pro', value: 'gpt-5.4-pro' },
    { label: 'gpt-5.3-chat', value: 'gpt-5.3-chat' },
    { label: 'gpt-5.2', value: 'gpt-5.2' },
    { label: 'gpt-5.2-chat', value: 'gpt-5.2-chat' },
    { label: 'gpt-5.2-pro', value: 'gpt-5.2-pro' },
    { label: 'gpt-5.1', value: 'gpt-5.1' },
    { label: 'gpt-5.1-chat', value: 'gpt-5.1-chat' },
    { label: 'gpt-5', value: 'gpt-5' },
    { label: 'gpt-5-mini', value: 'gpt-5-mini' },
    { label: 'gpt-5-nano', value: 'gpt-5-nano' },
    { label: 'gpt-5-pro', value: 'gpt-5-pro' },
    { label: 'gpt-4.1', value: 'gpt-4.1' },
    { label: 'gpt-4.1-mini', value: 'gpt-4.1-mini' },
    { label: 'gpt-4o', value: 'gpt-4o' },
    { label: 'gpt-4o-mini', value: 'gpt-4o-mini' },
  ];
  const fallbackTestModelOptions: TestModelOptionsResult = {
    kiro: [
      { label: 'auto', value: 'auto' },
      { label: 'claude-sonnet-4.5', value: 'claude-sonnet-4.5' },
      { label: 'simple-task', value: 'simple-task' },
      { label: 'claude-haiku-4.5', value: 'claude-haiku-4.5' },
    ],
    openAi: fallbackOpenAiStyleTestModels,
    google: [
      { label: 'auto (google/gemini-2.5-flash)', value: 'auto' },
      { label: 'google/gemini-2.5-pro', value: 'google/gemini-2.5-pro' },
      { label: 'google/gemini-2.5-flash', value: 'google/gemini-2.5-flash' },
    ],
    anthropic: [
      { label: 'auto (claude-sonnet-4.5)', value: 'auto' },
      { label: 'claude-sonnet-4.5', value: 'claude-sonnet-4.5' },
      { label: 'claude-opus-4.5', value: 'claude-opus-4.5' },
    ],
    codex: fallbackOpenAiStyleTestModels,
    deepSeek: [
      { label: 'auto (deepseek-v4-flash)', value: 'auto' },
      { label: 'deepseek-v4-flash', value: 'deepseek-v4-flash' },
      { label: 'deepseek-v4-pro', value: 'deepseek-v4-pro' },
    ],
    compatibleVendors: [],
  };
  const testModelOptions = ref<TestModelOptionsResult>(fallbackTestModelOptions);
  const testOptions = reactive({
    prompt: 'Reply OK in one short sentence.',
    onlyEnabled: true,
    updateStatus: true,
  });

  // testDetailJson / batchTestJson / testStatusType / copy 已随对话框迁移至 components/

  function latestTest(accountId: string) {
    return latestTestResults.value[accountId];
  }

  type TestModelGroup = 'kiro' | 'openAi' | 'google' | 'anthropic' | 'codex' | 'deepSeek';

  function isOfficialDeepSeekAccount(account: Account) {
    const provider = normalized(account.provider);
    if (provider === 'deepseek') return true;
    if (provider !== 'openai-compatible' && provider !== 'openaicompatibility') return false;
    try {
      return new URL(account.baseUrl ?? '').hostname.toLowerCase() === 'api.deepseek.com';
    } catch {
      return false;
    }
  }

  function accountTestModelGroup(account: Account): TestModelGroup {
    const provider = normalized(account.provider);
    const authMethod = normalized(account.authMethod);
    if (provider === 'codex' || authMethod === 'codex') return 'codex';
    if (isOfficialDeepSeekAccount(account)) return 'deepSeek';
    if (
      provider === 'google' ||
      provider === 'gemini' ||
      authMethod === 'google' ||
      authMethod === 'gemini'
    ) {
      return 'google';
    }
    if (provider === 'anthropic' || provider === 'claude' || authMethod === 'anthropic') {
      return 'anthropic';
    }
    if (
      provider === 'openai' ||
      provider === 'openai-compatible' ||
      provider === 'openaicompatibility' ||
      authMethod === 'api-key' ||
      authMethod === 'apikey' ||
      authMethod === 'openai-api-key'
    ) {
      return 'openAi';
    }
    return 'kiro';
  }

  function compatibleVendors() {
    return testModelOptions.value.compatibleVendors ?? [];
  }

  function vendorFor(account: Account) {
    const name = normalized(account.provider);
    return compatibleVendors().find((vendor) => normalized(vendor.name) === name);
  }

  function testModelsFor(account: Account): TestModelOption[] {
    const vendor = vendorFor(account);
    if (vendor?.models?.length) return vendor.models;
    if (isCustomOpenAiCompatibleProvider(account.provider, account.authMethod)) {
      return [{ label: 'auto', value: 'auto' }];
    }
    const group = accountTestModelGroup(account);
    return testModelOptions.value[group]?.length
      ? testModelOptions.value[group]
      : fallbackTestModelOptions[group];
  }

  function ensureTestModel(account: Account) {
    const options = testModelsFor(account);
    const current = testModelByAccount[account.accountId];
    if (!current || !options.some((option) => option.value === current)) {
      testModelByAccount[account.accountId] = options[0]?.value ?? 'auto';
    }
  }

  function selectedTestModel(account: Account) {
    ensureTestModel(account);
    return testModelByAccount[account.accountId] || 'auto';
  }

  function openTestDetail(row: Account) {
    const item = latestTest(row.accountId);
    if (!item) {
      ElMessage.warning(t('该账号还没有测试结果'));
      return;
    }
    testDetail.value = item;
    testDetailVisible.value = true;
  }

  async function testAccount(row: Account) {
    testingAccountId.value = row.accountId;
    try {
      const result: TestAccountsResult = await accountsApi.test({
        accountIds: [row.accountId],
        onlyEnabled: testOptions.onlyEnabled,
        model: selectedTestModel(row),
        prompt: testOptions.prompt,
        maxConcurrency: 1,
        updateStatus: testOptions.updateStatus,
      });
      const item = result.items[0];
      if (item) {
        latestTestResults.value = { ...latestTestResults.value, [row.accountId]: item };
        testDetail.value = item;
        testDetailVisible.value = true;
      }
      ElMessage.success(t('测试完成：{p0}', { p0: item?.status ?? 'UNKNOWN' }));
      await loadAccounts();
    } catch (err) {
      if (err instanceof ApiError) ElMessage.error(err.message);
    } finally {
      testingAccountId.value = null;
    }
  }

  async function loadTestModelOptions() {
    try {
      testModelOptions.value = await accountsApi.testModels();
    } catch (err) {
      if (err instanceof ApiError)
        ElMessage.warning(t('测试模型列表加载失败：{p0}', { p0: err.message }));
    }
  }

  /* ============= 一键测试所有账号 ============= */
  // 排队、并发、汇总在 bulkTest.ts，运行状态在 useBulkTest.ts；这里只管「测一个账号」怎么测、测完怎么更新页面。
  // 每个账号单独发一次测试请求（用它自己在「测试」里选的模型），所以结果一个个出来，随时可以停。

  const bulkDialogVisible = ref(false);
  const bulkResultVisible = ref(false);

  function inactiveReason(kind: ReturnType<typeof inactiveKind>) {
    if (kind === 'disabled') return t('账号已停用');
    if (kind === 'suspended') return t('账号已挂起');
    return t('账号额度已用完');
  }

  async function testOneForBulk(account: Account, options: BulkTestRunOptions) {
    // 已停用 / 挂起 / 额度用完的账号默认不测（也就不会被「更新账号状态」改动）
    const inactive = inactiveKind(account);
    if (inactive && !options.includeInactive) {
      return skippedItem(account, inactiveReason(inactive));
    }
    const model = selectedTestModel(account);
    const result = await accountsApi.test(
      {
        accountIds: [account.accountId],
        onlyEnabled: !options.includeInactive,
        model,
        prompt: testOptions.prompt,
        maxConcurrency: 1,
        updateStatus: options.updateStatus,
      },
      // 一个账号测失败是结果的一部分，不弹全局提示；上游慢的账号给足时间，免得还没测完就算超时
      { silent: true, timeout: 120_000 },
    );
    return result.items[0] ?? failedItem(account, new Error(t('后台没有返回这个账号的测试结果')), model);
  }

  const bulk = useBulkAccountTest({
    run: testOneForBulk,
    onItem: (account, item) => {
      latestTestResults.value[account.accountId] = item;
    },
    onDone: async (result, info) => {
      // 测试可能改了账号的状态、用量和最近使用时间
      await loadAccounts();
      const counts = { p0: result.success, p1: result.failed, p2: result.skipped };
      const text = info.stopped
        ? t('已停止：测了 {p0} 个账号，成功 {p1}，失败 {p2}，跳过 {p3}', {
            p0: result.total,
            p1: result.success,
            p2: result.failed,
            p3: result.skipped,
          })
        : t('测试完成：成功 {p0}，失败 {p1}，跳过 {p2}', counts);
      if (result.failed > 0) ElMessage.warning(text);
      else ElMessage.success(text);
    },
  });
  // 解构出来才能在模板里直接当值用（嵌在对象里的 ref 模板不会自动解开）
  const {
    running: bulkRunning,
    stopping: bulkStopping,
    total: bulkTotal,
    done: bulkDone,
    success: bulkSuccess,
    failed: bulkFailed,
    skipped: bulkSkipped,
    notRun: bulkNotRun,
    result: bulkResult,
  } = bulk;

  function openBulkTest() {
    if (bulkRunning.value) return;
    bulkDialogVisible.value = true;
  }

  function startBulkTest(scope: BulkTestScope, options: BulkTestRunOptions) {
    const targets = pickScope(scope, {
      all: accounts.value,
      filtered: visibleAccounts.value,
      selected: selection.value,
    });
    bulkDialogVisible.value = false;
    if (targets.length === 0) {
      ElMessage.info(t('没有可测试的账号'));
      return;
    }
    void bulk.start(targets, options);
  }

  function showBulkDetail(item: TestAccountItem) {
    testDetail.value = item;
    testDetailVisible.value = true;
  }

  /* ============= 批量导入 ============= */
  // 导入解析、提交与结果展示已迁移至 components/ImportDialog.vue

  const importVisible = ref(false);

  function openImport() {
    importVisible.value = true;
  }

  function formatLastUsed(value: string | null | undefined) {
    if (!value) return t('尚未使用');
    const at = new Date(value);
    if (Number.isNaN(at.getTime())) return t('尚未使用');
    const elapsed = Date.now() - at.getTime();
    if (elapsed < 60_000) return t('刚刚');
    if (elapsed < 3_600_000) return t('{p0} 分钟前', { p0: Math.floor(elapsed / 60_000) });
    if (elapsed < 86_400_000) return t('{p0} 小时前', { p0: Math.floor(elapsed / 3_600_000) });
    if (elapsed < 7 * 86_400_000) return t('{p0} 天前', { p0: Math.floor(elapsed / 86_400_000) });
    return formatDateTime(value).slice(0, 16);
  }

  function handleCommand(command: string, row: Account) {
    if (command === 'toggle') {
      toggleEnabled(row);
    } else if (command === 'suspend') {
      suspend(row);
    } else if (command === 'reset') {
      resetAccount(row);
    } else if (command === 'reauthorize') {
      openChatGptOAuth(row.accountId);
    } else if (command.startsWith('wb-')) {
      void runWorkBuddyCommand(command, row);
    } else if (command === 'remove') {
      removeAccount(row);
    }
  }

  onMounted(async () => {
    workbuddy.start();
    await Promise.all([loadAccounts(), loadTestModelOptions()]);
  });
</script>

<template>
  <div class="account-list-view">
    <PageSection :title="t('账号管理')" :subtitle="t('上游资源')" :icon="CreditCard">
      <template #actions>
        <el-button type="primary" :icon="Plus" @click="openCreate()">{{ t('新建账号') }}</el-button>
        <el-button @click="openImport">{{ t('批量导入') }}</el-button>
        <el-button
          :icon="VideoPlay"
          :loading="bulkRunning"
          :disabled="loading || accounts.length === 0"
          @click="openBulkTest"
        >
          {{ t('一键测试') }}
        </el-button>
        <el-button
          type="danger"
          plain
          :loading="clearingAccounts"
          :disabled="loading || accounts.length === 0"
          @click="clearAllAccounts"
        >
          {{ t('清空全部') }}
        </el-button>
      </template>
      <template #summary>
        <MetricsPanel :items="accountMetrics" />
      </template>
      <template #toolbar>
        <el-input
          v-model="keyword"
          :prefix-icon="Search"
          :placeholder="t('搜索账号 ID / 邮箱 / 平台 / Base URL')"
          clearable
          class="search-input"
        />
        <el-select v-model="statusFilter" :aria-label="t('筛选状态')">
          <el-option :label="t('全部状态')" value="all" />
          <el-option :label="t('正常运行')" value="active" />
          <el-option :label="t('异常 / 停用')" value="abnormal" />
        </el-select>
        <el-select
          v-if="showTiers"
          v-model="tierFilter"
          clearable
          :placeholder="t('全部号池')"
          :aria-label="t('筛选号池')"
        >
          <el-option
            v-for="option in tierOptions"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
          <el-option :label="t('不在任何号池')" :value="NO_TIER_FILTER" />
        </el-select>
        <el-button v-if="showTiers" :disabled="!selection.length" @click="setTierVisible = true">
          {{ t('设为号池…') }}{{ selection.length ? ` (${selection.length})` : '' }}
        </el-button>
        <span class="toolbar-count">
          {{
            hasFilter
              ? t('筛选 {p0} / {p1}', { p0: visibleAccounts.length, p1: accounts.length })
              : t('{p0} 个账号', { p0: accounts.length })
          }}
        </span>
        <el-tooltip :content="t('刷新账号')">
          <el-button
            :icon="Refresh"
            :aria-label="t('刷新账号')"
            :loading="loading"
            @click="loadAccounts()"
          />
        </el-tooltip>
      </template>

      <WorkBuddyNotices @resume="openCreate('workbuddy')" />

      <BulkTestProgress
        :running="bulkRunning"
        :stopping="bulkStopping"
        :total="bulkTotal"
        :done="bulkDone"
        :success="bulkSuccess"
        :failed="bulkFailed"
        :skipped="bulkSkipped"
        :not-run="bulkNotRun"
        :result="bulkResult"
        @stop="bulk.stop"
        @show-result="bulkResultVisible = true"
        @dismiss="bulk.dismiss"
      />

      <el-table
        v-loading="loading"
        class="account-table"
        :data="visibleAccounts"
        @selection-change="(rows: Account[]) => (selection = rows)"
      >
        <template #empty>
          <el-empty
            :image-size="88"
            :description="hasFilter ? t('没有匹配的账号，试试换个筛选条件') : t('还没有上游账号')"
          >
            <template v-if="!hasFilter">
              <el-button type="primary" :icon="Plus" @click="openCreate()">
                {{
                  t('新建账号')
                }}
              </el-button>
              <el-button @click="openImport">{{ t('批量导入') }}</el-button>
            </template>
          </el-empty>
        </template>
        <el-table-column v-if="showTiers" type="selection" width="44" />
        <el-table-column :label="t('账号类型')" min-width="168" width="180">
          <template #default="{ row }">
            <ProviderBadge
              :provider="row.provider"
              :auth-method="row.authMethod"
              :color="vendorFor(row)?.color"
              :icon="vendorFor(row)?.icon"
            />
          </template>
        </el-table-column>
        <el-table-column :label="t('邮箱 / 账号 ID')" min-width="180">
          <template #default="{ row }">
            <div class="email-id-cell">
              <strong class="email-text" :title="row.email">{{ row.email || '—' }}</strong>
              <span class="id-subtext" :title="row.accountId">{{
                shorten(row.accountId, 10, 6)
              }}</span>
              <WorkBuddyRowNote v-if="workbuddyRow(row)" :row="workbuddyRow(row)!" />
            </div>
          </template>
        </el-table-column>
        <el-table-column label="Base URL" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="url-text">{{ row.baseUrl ? shorten(row.baseUrl, 24, 10) : '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('区域')" width="88">
          <template #default="{ row }">
            <span class="region-text">{{ row.region || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('状态')" width="108">
          <template #default="{ row }">
            <span class="account-state" :class="`is-${statusOf(row).tone}`">
              <i />{{ statusOf(row).label }}
            </span>
            <WorkBuddyStatusNote v-if="workbuddyRow(row)" :row="workbuddyRow(row)!" />
          </template>
        </el-table-column>
        <el-table-column v-if="showTiers" :label="t('号源级别')" min-width="150">
          <template #default="{ row }">
            <div class="tier-cell">
              <el-tooltip
                v-for="placed in placementIndex.get(row.accountId) ?? []"
                :key="placed.vendor"
                :content="placedHint(placed)"
                placement="top"
              >
                <el-tag size="small" effect="light" :type="placed.active ? 'primary' : 'info'">
                  <el-icon v-if="placed.rule === 'MEMBER_ROW'" class="tier-pin"><Paperclip /></el-icon>
                  {{ placedLabel(placed, tiersWithVendor) }}
                </el-tag>
              </el-tooltip>
              <span v-if="!placementIndex.has(row.accountId)" class="region-text">—</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('请求 / 错误')" width="120">
          <template #default="{ row }">
            <div class="req-cell">
              <b>{{ formatNumber(row.requestCount) }}</b>
              <span :class="{ 'is-error': (row.errorCount || 0) > 0 }">{{
                formatNumber(row.errorCount)
              }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column :label="t('可用配额')" width="180">
          <template #default="{ row }">
            <WorkBuddyQuotaCell
              v-if="workbuddyRow(row)"
              :row="workbuddyRow(row)!"
              :checking="workbuddy.isBusy(`account:${row.accountId}:check`)"
              @check="runWorkBuddyCommand('wb-check', row)"
            />
            <QuotaCell
              v-else
              :account="row"
              :quota-state="openAiQuotas[row.accountId]"
              @refresh="(accountId) => fetchOpenAiQuota(accountId, true)"
            />
          </template>
        </el-table-column>
        <el-table-column :label="t('最近使用')" min-width="128">
          <template #default="{ row }">
            <span class="last-used" :title="row.lastUsedAt ? formatDateTime(row.lastUsedAt) : ''">
              {{ formatLastUsed(row.lastUsedAt) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column :label="t('操作')" width="168" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <el-tooltip :content="t('编辑')">
                <el-button text :aria-label="t('编辑账号')" @click="openEdit(row)">
                  <template #icon>
                    <AppIcon name="edit" width="13" height="13" />
                  </template>
                </el-button>
              </el-tooltip>
              <AccountTestPopover
                v-model:model="testModelByAccount[row.accountId]"
                v-model:prompt="testOptions.prompt"
                v-model:only-enabled="testOptions.onlyEnabled"
                v-model:update-status="testOptions.updateStatus"
                :latest-test="latestTest(row.accountId)"
                :testing="testingAccountId === row.accountId || bulk.isActive(row.accountId)"
                :model-options="testModelsFor(row)"
                @ensure-model="ensureTestModel(row)"
                @test="testAccount(row)"
                @show-detail="openTestDetail(row)"
              />
              <el-dropdown trigger="click" @command="(cmd: string) => handleCommand(cmd, row)">
                <button class="more-action" type="button" :aria-label="t('更多操作')">
                  <el-icon><MoreFilled /></el-icon>
                </button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="toggle">
                      {{ row.enabled ? t('停用') : t('启用') }}
                    </el-dropdown-item>
                    <el-dropdown-item command="suspend">{{ t('挂起') }}</el-dropdown-item>
                    <el-dropdown-item command="reset">{{ t('重置') }}</el-dropdown-item>
                    <el-dropdown-item v-if="isCodexAccount(row)" command="reauthorize">
                      {{ t('重新授权') }}
                    </el-dropdown-item>
                    <template v-if="workbuddyRow(row)">
                      <el-dropdown-item
                        v-if="workbuddyRow(row)!.actions.refresh"
                        command="wb-refresh"
                        divided
                      >
                        {{ t('刷新令牌') }}
                      </el-dropdown-item>
                      <el-dropdown-item command="wb-check" :divided="!workbuddyRow(row)!.actions.refresh">
                        {{ t('查询积分') }}
                      </el-dropdown-item>
                      <el-dropdown-item v-if="workbuddyRow(row)!.actions.register" command="wb-register">
                        {{ t('重新登记到宿主') }}
                      </el-dropdown-item>
                      <el-dropdown-item v-if="workbuddyRow(row)!.actions.relogin" command="wb-relogin">
                        {{ t('重新登录') }}
                      </el-dropdown-item>
                    </template>
                    <el-dropdown-item command="remove" divided>
                      <span class="dropdown-danger-text">{{ t('删除') }}</span>
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </PageSection>

    <!-- 新建 / 编辑对话框已抽离至 ./components/AccountFormDialog.vue -->
    <AccountFormDialog
      v-model:visible="formVisible"
      :mode="formMode"
      :account="editingAccount"
      :initial-type="createInitialType"
      @saved="
        () => {
          void loadAccounts();
          void loadTestModelOptions();
        }
      "
    />

    <!-- 批量导入对话框已抽离至 ./components/ImportDialog.vue -->
    <ImportDialog v-model:visible="importVisible" @imported="loadAccounts" />

    <!-- 单账号测试结果对话框已抽离至 ./components/TestDetailDialog.vue -->
    <TestDetailDialog v-model:visible="testDetailVisible" :detail="testDetail" />

    <!-- 一键测试：确认对话框（范围、并发、是否更新状态）和结束后的结果对话框 -->
    <BulkTestDialog
      v-model:visible="bulkDialogVisible"
      :all-count="accounts.length"
      :filtered-count="hasFilter ? visibleAccounts.length : null"
      :selected-count="selection.length"
      @start="startBulkTest"
    />
    <BatchTestResultDialog
      v-model:visible="bulkResultVisible"
      :result="bulkResult"
      @show-detail="showBulkDetail"
    />

    <ChatGptOAuthDialog
      v-model:visible="chatGptOAuthVisible"
      :account-id="chatGptOAuthAccountId"
      @saved="() => loadAccounts()"
    />

    <!-- 批量设为号池（号源分级） -->
    <SetSourceTierDialog
      v-model:visible="setTierVisible"
      :accounts="selection"
      @saved="onTiersSaved"
    />
  </div>
</template>

<style scoped lang="scss">
  // Scheduled test panel styling moved to DisabledSchedulePanel.vue
  // Row test popover styling moved to components/AccountTestPopover.vue

  // 批量复检结果样式已迁移至 components/BatchTestResultDialog.vue
  // 测试结果详情样式已迁移至 components/TestDetailDialog.vue
  // 批量导入样式（.import-summary / .import-drop-zone）已迁移至 components/ImportDialog.vue
  // 表单样式（.account-form-alert / .form-hint）已迁移至 components/AccountFormDialog.vue

  .account-list-view {
    min-width: 0;
  }

  .page-section__toolbar :deep(.el-select) {
    width: 148px;
  }

  .toolbar-count {
    margin-left: auto;
    color: var(--kp-text-secondary);
    font-size: 12px;
  }

  .email-id-cell {
    display: flex;
    flex-direction: column;
    gap: 5px;
    min-width: 0;

    .email-text {
      overflow: hidden;
      font-size: 13px;
      font-weight: 600;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .id-subtext {
      color: var(--kp-text-muted);
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 11px;
    }
  }

  .url-text,
  .region-text,
  .last-used {
    color: var(--kp-text-secondary);
    font-size: 12px;
  }

  .url-text {
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  }

  .tier-cell {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 4px;

    // 厂商名加号池名可能很长：标签在列里折行，不被截断
    :deep(.el-tag) {
      height: auto;
      max-width: 100%;
      padding-block: 2px;
      line-height: 1.5;
      white-space: normal;
    }

    .tier-pin {
      margin-right: 2px;
      vertical-align: -2px;
    }
  }

  .account-state {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    color: var(--kp-text-muted);
    font-size: 12px;

    i {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: currentColor;
    }

    &.is-success {
      color: var(--kp-success);
    }
    &.is-warning {
      color: var(--kp-warning);
    }
    &.is-danger {
      color: var(--kp-danger);
    }
  }

  .req-cell {
    display: flex;
    align-items: baseline;
    gap: 6px;
    font-variant-numeric: tabular-nums;

    b {
      font-size: 13px;
    }

    span {
      color: var(--kp-text-muted);
      font-size: 11px;

      &.is-error {
        color: var(--kp-danger);
      }
    }
  }

  .account-table {
    :deep(.el-table-fixed-column--right) {
      background-color: color-mix(in srgb, var(--kp-surface-strong) 92%, white) !important;
    }

    :deep(.row-actions .el-button) {
      margin: 0;
      padding: 7px;
    }
  }

  .row-actions {
    display: flex;
    align-items: center;
    gap: 2px;
    white-space: nowrap;
  }

  .more-action {
    width: 28px;
    height: 28px;
    display: inline-grid;
    place-items: center;
    padding: 0;
    border: 0;
    border-radius: 6px;
    background: transparent;
    color: var(--el-color-primary);
    cursor: pointer;

    &:hover,
    &:focus-visible {
      background: rgba(91, 141, 239, 0.1);
      outline: none;
    }
  }

  .dropdown-danger-text {
    color: var(--el-color-danger);
  }

  .search-input {
    width: 280px;
  }

  @media (max-width: 640px) {
    .search-input {
      width: 100%;
    }

    .toolbar-count {
      margin-left: 0;
      width: 100%;
    }
  }

  // Quota cell styling moved to components/QuotaCell.vue

  // 表单页签样式（.account-form-tabs）已迁移至 components/AccountFormDialog.vue
</style>
