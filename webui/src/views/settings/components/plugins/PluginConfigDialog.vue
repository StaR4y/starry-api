<script setup lang="ts">
  /**
   * 插件的 JSON 配置。插件在加载时读一次配置，所以正在运行的插件改完要重载才生效：可以保存后直接重载。
   * 配置里可能有密钥，关掉对话框就从页面里清掉；有没保存的修改时先问一句。
   */
  import { computed, ref, watch } from 'vue';
  import { ElMessage, ElMessageBox } from 'element-plus';
  import { Check, Refresh } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { pluginsApi, type PluginInfo } from '@/api/plugins';
  import { prettyJson } from './prettyJson';

  const open = defineModel<boolean>({ required: true });
  const props = defineProps<{ plugin: PluginInfo | null }>();
  const emit = defineEmits<{ reload: [plugin: PluginInfo] }>();

  const text = ref('');
  /** 读到的配置；和它不一样就是有没保存的修改 */
  const saved = ref('');
  const loading = ref(false);
  const saving = ref(false);
  let request = 0;

  const running = computed(() => props.plugin?.state === 'STARTED');
  /** 为什么还不能保存；空串表示可以 */
  const problem = computed(() => {
    try {
      const value: unknown = JSON.parse(text.value);
      const object = !!value && typeof value === 'object' && !Array.isArray(value);
      return object ? '' : t('配置必须为有效的 JSON 对象');
    } catch (error) {
      return t('不是有效的 JSON：{p0}', { p0: error instanceof Error ? error.message : '' });
    }
  });

  async function load() {
    const plugin = props.plugin;
    if (!plugin) return;
    const id = ++request;
    loading.value = true;
    try {
      const json = await pluginsApi.config(plugin.id);
      if (id === request) text.value = saved.value = prettyJson(json);
    } catch {
      // 全局提示已经说明原因；读不到就不让编辑，免得把空配置存回去
      if (id === request) open.value = false;
    } finally {
      if (id === request) loading.value = false;
    }
  }

  async function save(reload: boolean) {
    const plugin = props.plugin;
    if (!plugin || problem.value) return;
    saving.value = true;
    try {
      await pluginsApi.configure(plugin.id, text.value);
      open.value = false;
      if (reload) emit('reload', plugin);
      else ElMessage.success(running.value ? t('配置已保存，重载插件后生效') : t('配置已保存'));
    } catch {
      /* 全局提示已经说明原因，保留编辑中的内容 */
    } finally {
      saving.value = false;
    }
  }

  async function beforeClose(done: () => void) {
    if (text.value === saved.value) {
      done();
      return;
    }
    const discard = await ElMessageBox.confirm(
      t('配置有尚未保存的修改，关闭后将丢失。'),
      t('放弃修改？'),
      {
        type: 'warning',
        confirmButtonText: t('放弃修改'),
        cancelButtonText: t('继续编辑'),
      },
    )
      .then(() => true)
      .catch(() => false);
    if (discard) done();
  }

  function forget() {
    request += 1;
    text.value = saved.value = '';
  }

  watch(open, (visible) => {
    if (visible) void load();
  });
</script>

<template>
  <el-dialog
    v-model="open"
    append-to-body
    :title="t('{p0} · 配置', { p0: plugin?.id ?? '' })"
    width="min(720px, 94vw)"
    :close-on-click-modal="false"
    :close-on-press-escape="!saving"
    :show-close="!saving"
    :before-close="beforeClose"
    @closed="forget"
  >
    <el-input
      v-model="text"
      v-loading="loading"
      type="textarea"
      :rows="16"
      maxlength="65536"
      class="json"
      spellcheck="false"
      :disabled="loading || saving"
      :aria-label="t('插件 JSON 配置')"
    />
    <p class="note" :class="{ 'is-problem': !loading && problem }" role="status">
      <template v-if="loading">{{ t('正在读取…') }}</template>
      <template v-else-if="problem">{{ problem }}</template>
      <template v-else-if="running">{{ t('插件正在运行，重载后才会用上新的配置。') }}</template>
    </p>
    <template #footer>
      <div class="actions">
        <el-button
          class="tidy"
          text
          :disabled="loading || !!problem"
          @click="text = prettyJson(text)"
        >
          {{ t('整理格式') }}
        </el-button>
        <el-button :disabled="saving" @click="beforeClose(() => (open = false))">
          {{ t('取消') }}
        </el-button>
        <el-button
          :type="running ? undefined : 'primary'"
          :icon="Check"
          :loading="saving"
          :disabled="loading || !!problem"
          @click="save(false)"
        >
          {{ t('保存') }}
        </el-button>
        <el-button
          v-if="running"
          type="primary"
          :icon="Refresh"
          :loading="saving"
          :disabled="loading || !!problem"
          @click="save(true)"
        >
          {{ t('保存并重载') }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .json :deep(textarea) {
    font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
    font-size: 12.5px;
    line-height: 1.7;
  }

  .note {
    min-height: 20px;
    margin: 8px 0 0;
    font-size: 12.5px;
    line-height: 1.6;
    color: var(--kp-text-muted);
    overflow-wrap: anywhere;

    &.is-problem {
      color: var(--el-color-danger);
    }
  }

  .actions {
    display: flex;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 8px 12px;

    .el-button {
      margin: 0;
    }

    .tidy {
      margin-right: auto;
    }
  }
</style>
