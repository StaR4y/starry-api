<script setup lang="ts">
  /** 给运行中的插件发一条调试命令，看它返回的 JSON。命令由插件自己定义，约定俗成有 health。 */
  import { computed, ref, watch } from 'vue';
  import { VideoPlay } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { pluginsApi, type PluginInfo } from '@/api/plugins';
  import { ApiError } from '@/utils/http';
  import { formatDuration } from './pluginMeta';
  import { prettyJson } from './prettyJson';

  const open = defineModel<boolean>({ required: true });
  const props = defineProps<{ plugin: PluginInfo | null }>();
  const emit = defineEmits<{
    /** 命令执行完了，不论成败：它可能改变了插件的状态 */
    ran: [];
    /** 去运行日志看这个插件的堆栈 */
    logs: [plugin: PluginInfo];
  }>();

  const command = ref('health');
  const EMPTY = '{}';
  const input = ref(EMPTY);
  const running = ref(false);
  const answer = ref<{ ok: boolean; text: string; note: string } | null>(null);
  let request = 0;

  const problem = computed(() => {
    if (!/^[A-Za-z0-9_.-]{1,64}$/.test(command.value)) return t('调试命令格式无效');
    try {
      JSON.parse(input.value);
      return '';
    } catch {
      return t('参数必须为有效 JSON');
    }
  });

  async function run() {
    const plugin = props.plugin;
    if (!plugin || problem.value || running.value) return;
    const id = ++request;
    running.value = true;
    answer.value = null;
    try {
      const result = await pluginsApi.debug(plugin.id, command.value, input.value);
      if (id !== request) return;
      answer.value = { ok: true, text: prettyJson(result.json), note: formatDuration(result.durationMs) };
    } catch (error) {
      if (id !== request) return;
      answer.value = {
        ok: false,
        text: error instanceof Error ? error.message : t('操作失败'),
        note: error instanceof ApiError ? error.code : '',
      };
    } finally {
      if (id === request) running.value = false;
      emit('ran');
    }
  }

  /** 参数和结果里可能有敏感内容，关掉就清掉；命令留着，方便再试 */
  function forget() {
    request += 1;
    running.value = false;
    input.value = EMPTY;
    answer.value = null;
  }

  watch(
    () => props.plugin?.id,
    () => (command.value = 'health'),
  );
</script>

<template>
  <el-dialog
    v-model="open"
    append-to-body
    :title="t('{p0} · 调试', { p0: plugin?.id ?? '' })"
    width="min(720px, 94vw)"
    :close-on-click-modal="false"
    :close-on-press-escape="input.trim() === EMPTY"
    @closed="forget"
  >
    <el-form label-position="top" @submit.prevent="run">
      <el-form-item :label="t('命令')">
        <el-input v-model="command" maxlength="64" spellcheck="false" :disabled="running" />
      </el-form-item>
      <el-form-item :label="t('参数 JSON')">
        <el-input
          v-model="input"
          type="textarea"
          :rows="5"
          maxlength="65536"
          class="json"
          spellcheck="false"
          :disabled="running"
        />
      </el-form-item>
    </el-form>
    <section v-if="answer" class="answer" :class="{ 'is-failed': !answer.ok }" aria-live="polite">
      <header>
        <strong>{{ answer.ok ? t('执行结果') : t('执行失败') }}</strong>
        <code v-if="answer.note">{{ answer.note }}</code>
        <button v-if="!answer.ok && plugin" type="button" @click="emit('logs', plugin)">
          {{ t('看运行日志') }}
        </button>
      </header>
      <pre>{{ answer.text }}</pre>
    </section>
    <template #footer>
      <span v-if="problem" class="problem">{{ problem }}</span>
      <el-button
        type="primary"
        :icon="VideoPlay"
        :loading="running"
        :disabled="!!problem"
        @click="run"
      >
        {{ t('执行') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
  .json :deep(textarea) {
    font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
    font-size: 12.5px;
    line-height: 1.7;
  }

  .answer {
    overflow: hidden;
    border: 1px solid var(--el-border-color);
    border-radius: 8px;

    header {
      display: flex;
      align-items: baseline;
      gap: 10px;
      padding: 8px 14px;
      border-bottom: 1px solid var(--kp-divider);
      font-size: 12.5px;
    }

    code {
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    button {
      margin-left: auto;
      padding: 0;
      border: 0;
      font: inherit;
      color: var(--kp-primary);
      background: none;
      cursor: pointer;
    }

    pre {
      max-height: 320px;
      margin: 0;
      padding: 12px 14px;
      overflow: auto;
      font-family: ui-monospace, 'JetBrains Mono', 'SF Mono', Consolas, monospace;
      font-size: 12px;
      line-height: 1.65;
      color: var(--kp-text);
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }

    &.is-failed {
      border-color: color-mix(in srgb, var(--kp-danger) 45%, transparent);

      strong {
        color: var(--el-color-danger);
      }
    }
  }

  .problem {
    margin-right: 12px;
    font-size: 12.5px;
    color: var(--el-color-danger);
  }
</style>
