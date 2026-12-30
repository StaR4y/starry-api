<script setup lang="ts">
  /**
   * 插件开发：上方是概览（开发者模式、运行中的插件、近 24 小时的接口调用、要重启的原因），下面分三页：
   * 插件（装、启停、重载、配置、调试）、操作审计（谁调用了哪个接口、结果如何）、运行日志（插件的动静）。
   *
   * 页面只负责编排：状态与请求在这里，各部分是 components/plugins/ 下的子组件。分页和来源、结果、插件三个筛选记在地址里，
   * 所以概览的数字、插件的菜单都能直接跳到筛好的审计，刷新和后退也还在原处。
   * 全局 axios 拦截器已经为失败的请求弹出提示，这里不再重复提示。
   */
  import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
  import { useRoute, useRouter } from 'vue-router';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import { Connection, Reading, Refresh, Upload } from '@element-plus/icons-vue';
  import PageSection from '@/components/PageSection.vue';
  import { t } from '@/i18n';
  import {
    pluginsApi,
    type PluginAuditSummary,
    type PluginInfo,
    type PluginStatus,
  } from '@/api/plugins';
  import { docsLink } from '@/utils/docs';
  import DeveloperModeDialog from './components/plugins/DeveloperModeDialog.vue';
  import PluginAuditPanel from './components/plugins/PluginAuditPanel.vue';
  import PluginConfigDialog from './components/plugins/PluginConfigDialog.vue';
  import PluginDebugDialog from './components/plugins/PluginDebugDialog.vue';
  import PluginList from './components/plugins/PluginList.vue';
  import PluginLogPanel from './components/plugins/PluginLogPanel.vue';
  import PluginOverview from './components/plugins/PluginOverview.vue';
  import { MANY } from './components/plugins/pluginMeta';

  const MAX_JAR_BYTES = 32 * 1024 * 1024;

  const status = ref<PluginStatus | null>(null);
  const summary = ref<PluginAuditSummary | null>(null);
  const loadError = ref('');
  const loading = ref(false);
  /** 正在启停、重载、移除的插件 */
  const busy = reactive(new Set<string>());
  const uploading = ref(false);
  const switching = ref(false);
  const fileInput = ref<HTMLInputElement | null>(null);

  const editable = computed(() => !!status.value?.developerMode && !status.value.runtimeDisabled);
  /** 筛选里可选的插件：装着的，和近 24 小时调用过接口但已经移除的 */
  const pluginIds = computed(() =>
    [
      ...new Set([
        ...(status.value?.plugins ?? []).map((plugin) => plugin.id),
        ...(summary.value?.plugins ?? []).map((item) => item.pluginId),
        ...(filter.value.plugin ? [filter.value.plugin] : []),
      ]),
    ]
      .filter((id) => id !== MANY)
      .sort(),
  );

  /* ---------- 分页与筛选 ---------- */

  type Tab = 'plugins' | 'audit' | 'logs';
  interface Filter {
    plugin: string;
    source: string;
    outcome: string;
  }

  const route = useRoute();
  const router = useRouter();
  const query = (name: string) => {
    const value = route.query[name];
    return typeof value === 'string' ? value : '';
  };
  const tab = computed<Tab>(() => {
    const value = query('tab');
    return value === 'audit' || value === 'logs' ? value : 'plugins';
  });
  const filter = computed<Filter>(() => ({
    plugin: query('plugin'),
    source: query('source'),
    outcome: query('outcome'),
  }));

  function address(target: Tab, next: Partial<Filter>) {
    const wanted = Object.entries({ tab: target === 'plugins' ? '' : target, ...next });
    return { query: Object.fromEntries(wanted.filter(([, value]) => value)) };
  }

  /** 换一页，或从别处跳到筛好的一页：可以后退 */
  function show(target: Tab, next: Partial<Filter> = {}) {
    void router.push(address(target, next));
  }

  /** 改当前页的筛选：不留后退记录 */
  function narrow(change: Partial<Filter>) {
    void router.replace(address(tab.value, { ...filter.value, ...change }));
  }

  /** 在审计和日志之间切换时，看的还是同一个插件 */
  function onTab(name: string | number) {
    const target = name as Tab;
    if (target !== tab.value) show(target, target === 'plugins' ? {} : { plugin: filter.value.plugin });
  }

  /* ---------- 读取 ---------- */

  /** 每次重读加一，审计跟着重读 */
  const revision = ref(0);
  let request = 0;
  let gone = false;
  let timer: ReturnType<typeof setTimeout> | undefined;

  /** quiet：页面自己重读，不转圈、不弹提示 */
  async function load(quiet = false) {
    const id = ++request;
    clearTimeout(timer);
    if (!quiet) loading.value = true;
    try {
      // 还没有内容时失败写在页面中间，不用再弹一次
      const found = await pluginsApi.status({ silent: quiet || !status.value });
      if (id !== request) return;
      status.value = found;
      loadError.value = '';
    } catch (error) {
      if (id === request && !status.value) {
        loadError.value = error instanceof Error ? error.message : t('操作失败');
      }
    } finally {
      if (id === request) {
        loading.value = false;
        follow();
      }
    }
    if (quiet || !status.value?.root) return;
    revision.value += 1;
    void loadSummary();
  }

  /** 状态过一会儿自己会变的时候隔几秒重读：插件还在启停；等着重启服务（重启完，提示和插件的状态都该变回来） */
  function follow() {
    clearTimeout(timer);
    const moving = status.value?.plugins.some((plugin) =>
      ['STARTING', 'STOPPING'].includes(plugin.state),
    );
    if (gone || (!moving && !status.value?.restartRequired)) return;
    timer = setTimeout(() => (document.hidden ? follow() : void load(true)), moving ? 2_000 : 10_000);
  }

  async function loadSummary() {
    try {
      summary.value = await pluginsApi.auditSummary();
    } catch {
      // 只是附加的数字：取不到就不显示
      summary.value = null;
    }
  }

  function confirm(text: string, title: string, action: string) {
    return ElMessageBox.confirm(text, title, {
      type: 'warning',
      confirmButtonText: action,
      cancelButtonText: t('取消'),
    })
      .then(() => true)
      .catch(() => false);
  }

  /* ---------- 开发者模式 ---------- */

  const enableDialog = ref(false);

  async function toggleMode(enabled: boolean) {
    if (enabled) {
      enableDialog.value = true;
      return;
    }
    const confirmed = await confirm(
      t('将禁止加载第三方插件并尝试停止现有插件。已执行代码和持有的资源可能需要重启服务才能彻底清除。'),
      t('关闭开发者模式'),
      t('关闭开发者模式'),
    );
    if (!confirmed) return;
    switching.value = true;
    try {
      await pluginsApi.disable();
      ElMessage.success(t('开发者模式已关闭'));
    } catch {
      /* 已提示 */
    } finally {
      switching.value = false;
      await load();
    }
  }

  /* ---------- 插件 ---------- */

  async function upload(event: Event) {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file) return;
    if (!file.name.toLowerCase().endsWith('.jar') || file.size > MAX_JAR_BYTES) {
      ElMessage.warning(t('请选择不超过 32 MiB 的 JAR 文件'));
      return;
    }
    const confirmed = await confirm(
      t('插件安装后保持停止状态。同 ID 的已安装插件将被停止并替换，配置和数据保留。'),
      t('上传插件'),
      t('上传'),
    );
    if (!confirmed) return;
    uploading.value = true;
    try {
      await pluginsApi.upload(file);
      ElMessage.success(t('插件已安装'));
      if (tab.value !== 'plugins') show('plugins');
    } catch {
      /* 已提示 */
    } finally {
      uploading.value = false;
      await load();
    }
  }

  const DONE: Record<string, (id: string) => string> = {
    start: (id) => t('{p0} 已启动', { p0: id }),
    stop: (id) => t('{p0} 已停止', { p0: id }),
    reload: (id) => t('{p0} 已重载', { p0: id }),
    remove: (id) => t('{p0} 已移除', { p0: id }),
  };

  async function act(plugin: PluginInfo, operation: 'start' | 'stop' | 'reload' | 'remove') {
    if (operation === 'remove') {
      const confirmed = await confirm(
        t('移除 {p0}？它的配置会一起删除，数据目录保留。', { p0: plugin.id }),
        t('移除插件'),
        t('移除'),
      );
      if (!confirmed) return;
    }
    busy.add(plugin.id);
    try {
      await pluginsApi.action(plugin.id, operation);
      // 没清理干净的插件，清理成功了也仍然要等重启
      if (operation === 'stop' && plugin.state === 'RESTART_REQUIRED') {
        ElMessage.success(t('{p0} 清理完了，重启服务后可以再启动', { p0: plugin.id }));
      } else {
        ElMessage.success(DONE[operation](plugin.id));
      }
    } catch {
      /* 已提示；失败的原因刷新后显示在这个插件下面 */
    } finally {
      busy.delete(plugin.id);
      await load();
    }
  }

  const configuring = reactive({ open: false, plugin: null as PluginInfo | null });
  const debugging = reactive({ open: false, plugin: null as PluginInfo | null });

  function openAudit(plugin: PluginInfo, usage: boolean) {
    show('audit', { plugin: plugin.id, source: usage ? 'PLUGIN' : '' });
  }

  function openLogs(plugin: PluginInfo) {
    debugging.open = false;
    show('logs', { plugin: plugin.id });
  }

  onMounted(() => void load());
  onBeforeUnmount(() => {
    gone = true;
    request += 1;
    clearTimeout(timer);
  });
</script>

<template>
  <PageSection :title="t('插件开发')" :subtitle="t('运行与安全')" :icon="Connection">
    <template #actions>
      <el-button
        tag="a"
        :icon="Reading"
        :href="docsLink('PLUGINS.md')"
        target="_blank"
        rel="noopener noreferrer"
      >
        {{ t('使用说明') }}
      </el-button>
      <el-tooltip :content="t('刷新状态')" :trigger-keys="[]">
        <el-button
          :icon="Refresh"
          :loading="loading"
          :aria-label="t('刷新状态')"
          @click="load()"
        />
      </el-tooltip>
      <el-tooltip
        v-if="status?.root"
        :content="t('开启开发者模式后才能上传')"
        :disabled="editable"
        :trigger-keys="[]"
      >
        <span>
          <el-button
            type="primary"
            :icon="Upload"
            :disabled="!editable"
            :loading="uploading"
            @click="fileInput?.click()"
          >
            {{ t('上传 JAR') }}
          </el-button>
        </span>
      </el-tooltip>
      <input ref="fileInput" type="file" accept=".jar" hidden @change="upload">
    </template>

    <el-skeleton v-if="!status && !loadError" :rows="8" animated />
    <el-result
      v-else-if="!status"
      icon="warning"
      :title="t('插件状态加载失败')"
      :sub-title="loadError"
    >
      <template #extra>
        <el-button type="primary" :loading="loading" @click="load()">{{ t('重新加载') }}</el-button>
      </template>
    </el-result>
    <el-empty
      v-else-if="!status.root"
      :description="t('仅初始管理员 root 可以管理插件')"
      :image-size="80"
    />

    <div v-else class="plugin-page">
      <PluginOverview
        :status="status"
        :summary="summary"
        :switching="switching"
        @toggle="toggleMode"
        @audit="show('audit', $event)"
      />

      <!-- 离开一页就卸掉它：日志不在后台接着读，审计回来时是新的 -->
      <el-tabs :model-value="tab" class="plugin-page__tabs" @update:model-value="onTab">
        <el-tab-pane name="plugins" :label="t('插件列表')">
          <PluginList
            v-if="tab === 'plugins'"
            :plugins="status.plugins"
            :summary="summary"
            :editable="editable"
            :busy="busy"
            :uploading="uploading"
            @action="act"
            @configure="Object.assign(configuring, { open: true, plugin: $event })"
            @debug="Object.assign(debugging, { open: true, plugin: $event })"
            @audit="openAudit"
            @logs="openLogs"
            @upload="fileInput?.click()"
          />
        </el-tab-pane>
        <el-tab-pane name="audit" :label="t('操作审计')">
          <PluginAuditPanel
            v-if="tab === 'audit'"
            :plugin="filter.plugin"
            :source="filter.source"
            :outcome="filter.outcome"
            :plugins="pluginIds"
            :revision="revision"
            @filter="narrow"
          />
        </el-tab-pane>
        <el-tab-pane name="logs" :label="t('运行日志')">
          <PluginLogPanel
            v-if="tab === 'logs'"
            :plugin="filter.plugin"
            :plugins="pluginIds"
            @filter="narrow"
          />
        </el-tab-pane>
      </el-tabs>
    </div>

    <DeveloperModeDialog
      v-model="enableDialog"
      :root-email="status?.rootEmail ?? ''"
      @enabled="load()"
    />
    <PluginConfigDialog
      v-model="configuring.open"
      :plugin="configuring.plugin"
      @reload="act($event, 'reload')"
    />
    <PluginDebugDialog
      v-model="debugging.open"
      :plugin="debugging.plugin"
      @ran="load(true)"
      @logs="openLogs"
    />
  </PageSection>
</template>

<style scoped lang="scss">
  .plugin-page {
    display: flex;
    flex-direction: column;
    gap: 14px;
    min-width: 0;

    &__tabs {
      margin-top: 4px;

      :deep(.el-tabs__header) {
        margin-bottom: 14px;
      }

      /* 组件库默认把超出的裁掉，卡片的阴影和按钮的焦点框会缺一边 */
      :deep(.el-tabs__content) {
        overflow: visible;
      }
    }
  }
</style>
