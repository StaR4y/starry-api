<script setup lang="ts">
  /**
   * 规则页：规则从上到下就是应用顺序，每张卡片同时给出配置和命中统计。开关、拖动排序、删除、保存都是立刻调插件，
   * 没有草稿；编辑在抽屉里（面板根部的 RuleEditor）。导出把每条规则读出来拼成一个文件，导入先读成计划，
   * 让管理员看过、选好 id 冲突的处理，再逐条保存。
   */
  import { computed, ref } from 'vue';
  import { ElMessage } from 'element-plus';
  import { ArrowDown, Download, MagicStick, Plus, Upload } from '@element-plus/icons-vue';
  import { t } from '@/i18n';
  import { saveDownloadedFile } from '@/api/dataTransfer';
  import { isFailure, type InjectionRule, type InjectionRuleSummary } from '@/api/promptInjection';
  import RuleCard from './RuleCard.vue';
  import RuleImportDialog, { type ConflictPolicy } from './RuleImportDialog.vue';
  import SectionHead from './SectionHead.vue';
  import {
    buildExportFile,
    cloneRule,
    emptyRule,
    exportFileName,
    formatBytes,
    parseImportFile,
    ruleFromTemplate,
    type ExportTemplate,
    type ImportPlan,
  } from './promptInjectionMeta';
  import { useInjectionPanel } from './usePromptInjection';

  const panel = useInjectionPanel();

  const rules = computed(() => panel.rules.value);
  const canAdd = computed(() => rules.value.length < panel.limits.value.maxRules);
  /** 排序、导出或导入进行中：这时不让动列表 */
  const working = ref(false);
  const sorting = computed(() => panel.isBusy('order'));
  const locked = computed(() => working.value || sorting.value);

  const defaultTemplate = computed(() =>
    panel.templates.value.find((template) => template.id === 'dsh-purge-default'),
  );

  /* ---------- 添加 ---------- */

  function addBlank() {
    if (!canAdd.value) {
      ElMessage.warning(t('规则最多 {p0} 条', { p0: panel.limits.value.maxRules }));
      return;
    }
    panel.openNew(emptyRule());
  }

  function addFromTemplate(templateId: string | number | object) {
    const template = panel.templates.value.find((item) => item.id === templateId);
    if (!template) return;
    if (!canAdd.value) {
      ElMessage.warning(t('规则最多 {p0} 条', { p0: panel.limits.value.maxRules }));
      return;
    }
    panel.openNew(ruleFromTemplate(template));
  }

  /** 空列表时的一键添加：用和旧版默认一样的设置（系统提示词末尾、不含流式请求）直接保存 */
  async function addDefault() {
    const template = defaultTemplate.value;
    if (!template) {
      addBlank();
      return;
    }
    const rule = ruleFromTemplate(template);
    rule.match.streaming = 'never';
    working.value = true;
    try {
      const result = await panel.saveRule(rule);
      if (!result) return;
      if (isFailure(result)) ElMessage.error(result.message);
      else ElMessage.success(t('已添加'));
    } finally {
      working.value = false;
    }
  }

  async function duplicate(rule: InjectionRuleSummary, index: number) {
    const full = await panel.fetchRule(rule.id);
    if (!full) return;
    panel.openNew(cloneRule(full, panel.limits.value.maxNameChars), index + 1);
  }

  /* ---------- 顺序 ---------- */

  function move(from: number, to: number) {
    if (to < 0 || to >= rules.value.length || from === to) return;
    const ids = rules.value.map((rule) => rule.id);
    const [moved] = ids.splice(from, 1);
    ids.splice(to, 0, moved);
    void panel.reorder(ids);
  }

  const dragId = ref('');
  const dropId = ref('');

  function onDragStart(event: DragEvent, rule: InjectionRuleSummary) {
    if (locked.value) {
      event.preventDefault();
      return;
    }
    dragId.value = rule.id;
    if (!event.dataTransfer) return;
    event.dataTransfer.effectAllowed = 'move';
    event.dataTransfer.setData('text/plain', rule.id);
    const card = (event.currentTarget as HTMLElement | null)?.closest('.rule-card');
    if (card) event.dataTransfer.setDragImage(card, 24, 24);
  }

  function onDrop(target: InjectionRuleSummary) {
    const from = rules.value.findIndex((rule) => rule.id === dragId.value);
    const to = rules.value.findIndex((rule) => rule.id === target.id);
    dragId.value = '';
    dropId.value = '';
    if (from >= 0 && to >= 0 && from !== to) move(from, to);
  }

  function onDragEnd() {
    dragId.value = '';
    dropId.value = '';
  }

  /* ---------- 导出 ---------- */

  /** 读出每条规则的完整内容和它们引用的、不是原装的模板，在浏览器里拼成一个文件下载 */
  async function exportRules(subset?: InjectionRuleSummary) {
    const chosen = subset ? [subset] : rules.value;
    if (!chosen.length) return;
    working.value = true;
    try {
      const full: InjectionRule[] = [];
      for (const summary of chosen) {
        const result = await panel.client.getRule(summary.id);
        if (isFailure(result)) {
          ElMessage.error(result.message);
          return;
        }
        full.push(result.rule);
      }
      const templates: ExportTemplate[] = [];
      const wanted = new Set(
        full
          .filter((rule) => rule.content.kind === 'template')
          .map((rule) => rule.content.templateId),
      );
      for (const id of wanted) {
        const summary = panel.templates.value.find((template) => template.id === id);
        // 原装且没改过的模板在哪个实例上都有，不用带
        if (!summary || (summary.builtin && !summary.overridden)) continue;
        const result = await panel.client.getTemplate(id);
        if (isFailure(result) || result.template.truncated) {
          ElMessage.warning(t('模板「{p0}」太大或只读，没有放进导出文件。', { p0: summary.name }));
          continue;
        }
        const { name, description, tags, text } = result.template;
        templates.push({ id, name, description, tags, text });
      }
      const now = new Date();
      const file = buildExportFile(full, templates, now);
      saveDownloadedFile({
        blob: new Blob([JSON.stringify(file, null, 2)], { type: 'application/json' }),
        fileName: subset ? `prompt-injection-${subset.id}.json` : exportFileName(now),
      });
      ElMessage.success(t('已导出 {p0} 条规则', { p0: full.length }));
    } catch {
      /* 请求失败时全局拦截器已经提示 */
    } finally {
      working.value = false;
    }
  }

  /* ---------- 导入 ---------- */

  const fileInput = ref<HTMLInputElement | null>(null);
  const importState = ref<{ open: boolean; plan: ImportPlan | null; importing: boolean }>({
    open: false,
    plan: null,
    importing: false,
  });

  function pickFile() {
    fileInput.value?.click();
  }

  async function onFile(event: Event) {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file) return;
    if (file.size > 5 * 1024 * 1024) {
      ElMessage.error(t('文件太大，导入文件不超过 5 MiB'));
      return;
    }
    const plan = parseImportFile(
      await file.text(),
      panel.limits.value,
      panel.templates.value.map((template) => template.id),
    );
    if (!plan.rules.length) {
      ElMessage.error(plan.errors[0] ?? t('文件里没有规则'));
      return;
    }
    importState.value = { open: true, plan, importing: false };
  }

  async function runImport(policy: ConflictPolicy, enable: boolean) {
    const plan = importState.value.plan;
    if (!plan) return;
    importState.value.importing = true;
    working.value = true;
    const existing = new Set(rules.value.map((rule) => rule.id));
    const failures: string[] = [];
    let imported = 0;
    try {
      const knownTemplates = new Set(panel.templates.value.map((template) => template.id));
      for (const template of plan.templates) {
        if (knownTemplates.has(template.id)) continue;
        const result = await panel.saveTemplate(template, false);
        if (!result || isFailure(result)) {
          failures.push(
            `${template.name}: ${result && isFailure(result) ? result.message : t('保存失败')}`,
          );
        }
      }
      for (const item of plan.rules) {
        if (Object.keys(item.problems).length > 0) continue;
        let rule = { ...item.rule };
        // 别人给的文件里的文字会注入到所有匹配的请求：没有明确勾选「立即启用」就一律先停用
        if (!enable) rule.enabled = false;
        if (rule.id && existing.has(rule.id)) {
          if (policy === 'skip') continue;
          // 另存：新 id 由插件生成，名字加「副本」，和原来的区分开
          if (policy === 'copy') rule = cloneRule(rule, panel.limits.value.maxNameChars);
        }
        const result = await panel.saveRule(rule, undefined, false);
        if (!result) {
          failures.push(`${rule.name}: ${t('保存失败')}`);
        } else if (isFailure(result)) {
          failures.push(`${rule.name}: ${result.message}`);
        } else {
          imported += 1;
          existing.add(result.rule.id);
        }
      }
    } finally {
      importState.value = { open: false, plan: null, importing: false };
      working.value = false;
      await panel.load();
    }
    if (imported > 0) ElMessage.success(t('已导入 {p0} 条规则', { p0: imported }));
    if (failures.length > 0) {
      ElMessage.error({
        message: t('{p0} 项导入失败：{p1}', {
          p0: failures.length,
          p1: failures.slice(0, 3).join('；'),
        }),
        duration: 8000,
      });
    }
  }
</script>

<template>
  <section class="rules" :aria-label="t('注入规则')">
    <SectionHead :title="t('注入规则')" :count="rules.length">
      <el-button :icon="Upload" :disabled="locked || !canAdd" @click="pickFile">
        {{ t('导入') }}
      </el-button>
      <el-button :icon="Download" :disabled="locked || !rules.length" @click="exportRules()">
        {{ t('导出') }}
      </el-button>
      <el-dropdown
        v-if="panel.templates.value.length"
        trigger="click"
        :disabled="locked || !canAdd"
        @command="addFromTemplate"
      >
        <el-button :icon="MagicStick" :disabled="locked || !canAdd">
          {{ t('从模板新建') }}
          <el-icon class="el-icon--right"><ArrowDown /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu class="rules__templates">
            <el-dropdown-item
              v-for="template in panel.templates.value"
              :key="template.id"
              :command="template.id"
            >
              <span class="rules__template">
                <strong>{{ template.name }}</strong>
                <small>{{ formatBytes(template.bytes) }}</small>
              </span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button type="primary" :icon="Plus" :disabled="locked || !canAdd" @click="addBlank">
        {{ t('添加规则') }}
      </el-button>
    </SectionHead>

    <input ref="fileInput" type="file" accept=".json" hidden @change="onFile">

    <ol v-if="rules.length" class="rules__list">
      <li
        v-for="(rule, index) in rules"
        :key="rule.id"
        class="rules__step"
        :class="{
          'is-dragging': dragId === rule.id,
          'is-drop-target': !!dragId && dropId === rule.id && dragId !== rule.id,
        }"
        @dragover.prevent="dragId && (dropId = rule.id)"
        @drop.prevent="onDrop(rule)"
      >
        <RuleCard
          :rule="rule"
          :index="index"
          :count="rules.length"
          :context="panel.labelContext"
          :busy="panel.isBusy(`rule:${rule.id}`)"
          :disabled="locked"
          :can-copy="canAdd"
          @edit="panel.openEdit(rule)"
          @duplicate="duplicate(rule, index)"
          @remove="panel.removeRule(rule)"
          @export="exportRules(rule)"
          @move="move(index, $event)"
          @toggle="panel.toggleRule(rule, $event)"
          @drag-start="onDragStart($event, rule)"
          @drag-end="onDragEnd"
        />
      </li>
    </ol>

    <div v-else class="rules__empty surface-card">
      <strong>{{ t('还没有规则') }}</strong>
      <p>
        {{ t('一条规则决定把什么文本、加到请求的哪里、对哪些请求生效。没有规则时请求原样转发。') }}
      </p>
      <div class="rules__empty-actions">
        <el-button v-if="defaultTemplate" :icon="MagicStick" :loading="working" @click="addDefault">
          {{ t('添加默认规则') }}
        </el-button>
        <el-button :icon="Upload" :disabled="working" @click="pickFile">{{ t('导入') }}</el-button>
        <el-button type="primary" :icon="Plus" :disabled="working" @click="addBlank">
          {{ t('添加规则') }}
        </el-button>
      </div>
    </div>

    <RuleImportDialog
      v-model="importState.open"
      :plan="importState.plan"
      :existing-ids="rules.map((rule) => rule.id)"
      :template-ids="panel.templates.value.map((template) => template.id)"
      :room="panel.limits.value.maxRules - rules.length"
      :importing="importState.importing"
      @confirm="runImport"
    />
  </section>
</template>

<style scoped lang="scss">
  .rules {
    min-width: 0;

    &__list {
      display: flex;
      flex-direction: column;
      gap: 10px;
      margin: 0;
      padding: 0;
      list-style: none;
    }

    &__step {
      position: relative;
      border-radius: 10px;
      transition: opacity 0.16s ease;

      &.is-dragging {
        opacity: 0.45;
      }

      &.is-drop-target :deep(.rule-card) {
        border-color: var(--kp-primary);
        box-shadow: 0 0 0 2px var(--kp-primary-soft);
      }
    }

    &__template {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 24px;
      min-width: 220px;

      small {
        color: var(--kp-text-muted);
        font-variant-numeric: tabular-nums;
      }
    }

    &__empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 8px;
      padding: 40px 20px;
      text-align: center;

      strong {
        font-size: 15px;
        color: var(--kp-text);
      }

      p {
        max-width: 420px;
        margin: 0;
        font-size: 13px;
        line-height: 1.6;
        color: var(--kp-text-muted);
      }
    }

    &__empty-actions {
      display: flex;
      flex-wrap: wrap;
      justify-content: center;
      gap: 10px;
      margin-top: 8px;

      .el-button {
        margin: 0;
      }
    }
  }
</style>

<!-- 下拉菜单渲染在 body 下面，带不上这个组件的 scoped 标记 -->
<style lang="scss">
  .rules__templates.el-dropdown-menu {
    max-height: 320px;
    overflow-y: auto;
  }
</style>
