<script setup lang="ts">
  /**
   * 导入账号：两种来源——「上传文件」（一次可以多选 .json，或者直接选 WorkBuddy Manager「导出账号」得到的 accounts.zip，
   * 也可以把文件拖进来）和「粘贴 JSON」（一个对象、对象数组，或带 accounts 数组的对象）。站点默认自动识别
   * （按凭证里的 domain / realm 判断，凭证里没写明时才用选的）。内容多了会分批发给插件，导入后显示导入了几个
   * （更新的标「已更新」）、跳过了几个和原因（对回到具体的文件）。
   * 读出来的内容只在这个页签的内存里：处理完的账号立刻拿掉（全部处理完就全清掉），关掉对话框也一并丢掉；从不回显、记录或存到别处。
   * 没处理完的（一轮最多发 1000 个、某一批失败没发出去的）留在原处，再点一次导入只发这些。
   * 导入进行中不能关对话框（见 ImportDialog），否则结果没人看得到。
   * 提交前先做预检（空、不是 JSON、不是对象、压缩包不对），账号凭证是否有效由插件判断。
   */
  import { computed, markRaw, ref } from 'vue';
  import { t } from '@/i18n';
  import {
    SITES,
    importRunSummary,
    importSiteParam,
    precheckImport,
    siteLabel,
    type ImportSiteChoice,
  } from './workbuddyMeta';
  import {
    IMPORT_MAX_ACCOUNTS,
    IMPORT_MAX_FILES,
    dedupeEntries,
    emptyPlan,
    fileLabel,
    mergePlans,
    planBatches,
    planFromFile,
    planFromText,
    sourceLabel,
    splitForRun,
    unsentAfter,
    type BatchPlan,
    type ImportEntry,
    type ImportPlan,
    type ImportSkip,
  } from './importSources';
  import type { WorkBuddyImportResult } from '@/api/workbuddy';
  import { useWorkBuddyPanel } from './useWorkBuddy';

  type Mode = 'files' | 'paste';

  interface PickedFile {
    id: number;
    /** 显示用的名字（已经清洗过） */
    name: string;
    plan: ImportPlan;
  }

  interface Finished {
    imported: WorkBuddyImportResult['imported'];
    skipped: ImportSkip[];
    /** 某一批整个失败时的说明；空表示每一批都有回答 */
    failure: string;
    /** 因为失败没发出去的账号数 */
    notSent: number;
    /** 这一轮放不下、还留在输入里等下一轮的账号数 */
    deferred: number;
  }

  const emit = defineEmits<{
    /** 点了「完成」：嵌在弹窗里用时，由弹窗关掉自己 */
    (e: 'done'): void;
  }>();

  const panel = useWorkBuddyPanel();
  const mode = ref<Mode>('files');
  /** auto 是自动识别：不带 site，插件按凭证里的 domain / realm 判断；管理员选了站点才带（插件只在凭证里没有可判断的信息时才用它） */
  const site = ref<ImportSiteChoice>('auto');
  const text = ref('');
  const picked = ref<PickedFile[]>([]);
  /** 还没读完的「选了一批文件」的次数；大于 0 就是正在读 */
  const pendingReads = ref(0);
  const reading = computed(() => pendingReads.value > 0);
  const dragging = ref(false);
  const tooManyFiles = ref(false);
  const fileInput = ref<HTMLInputElement | null>(null);
  const finished = ref<Finished | null>(null);
  let nextId = 1;
  /** 一批一批排队读：拖进来的和点按钮选的不会同时在读，文件个数的上限也不会被两路同时越过 */
  let readQueue: Promise<void> = Promise.resolve();

  const pasteCheck = computed(() => (text.value.trim() ? precheckImport(text.value) : null));
  /** 当前来源里能导入的账号和导入前就知道不行的项（同一个 uid 只留第一个） */
  const plan = computed<ImportPlan>(() => {
    const source =
      mode.value === 'files'
        ? mergePlans(picked.value.map((file) => file.plan))
        : pasteCheck.value?.ok
          ? planFromText(t('粘贴的内容'), text.value)
          : emptyPlan();
    return dedupeEntries(source);
  });
  const problemRows = computed(() =>
    plan.value.problems.map((problem) => ({ label: sourceLabel(problem), reason: problem.reason })),
  );
  const importing = computed(() => panel.isBusy('import'));
  const count = computed(() => plan.value.entries.length);
  /** 一轮最多发 IMPORT_MAX_ACCOUNTS 个，多出来的留着下一轮 */
  const deferred = computed(() => Math.max(0, count.value - IMPORT_MAX_ACCOUNTS));

  function readFiles(files: File[]) {
    if (files.length === 0 || importing.value) return;
    pendingReads.value += 1;
    tooManyFiles.value = false;
    readQueue = readQueue
      .then(async () => {
        for (const file of files) {
          if (picked.value.length >= IMPORT_MAX_FILES) {
            tooManyFiles.value = true;
            break;
          }
          // 读出来的账号不需要被 Vue 一层层包成响应式对象：标成原始对象，之后拿它们互相比较（谁处理过了）才对得上
          const filePlan = markRaw(await planFromFile(file));
          picked.value.push({ id: nextId++, name: fileLabel(file.name), plan: filePlan });
        }
      })
      .catch(() => undefined)
      .finally(() => {
        pendingReads.value -= 1;
      });
  }

  function onPick(event: Event) {
    const input = event.target as HTMLInputElement;
    const files = Array.from(input.files ?? []);
    // 清掉选择，同一个文件移除后还能再选
    input.value = '';
    readFiles(files);
  }

  function onDrop(event: DragEvent) {
    dragging.value = false;
    readFiles(Array.from(event.dataTransfer?.files ?? []));
  }

  function removeFile(id: number) {
    picked.value = picked.value.filter((file) => file.id !== id);
    tooManyFiles.value = false;
  }

  function clearInputs() {
    text.value = '';
    picked.value = [];
    tooManyFiles.value = false;
  }

  /**
   * 一轮导入之后，输入里只留没处理的账号（留到下一轮的、某一批失败没发出去的）：处理过的拿掉，
   * 再导入一次就不会把导入过的账号又发一遍。全部处理完就把两种来源的内容都清掉（凭证用完即清）。
   */
  function keepOnly(unsent: ImportEntry[]) {
    if (unsent.length === 0) {
      clearInputs();
      return;
    }
    const keep = new Set(unsent);
    if (mode.value === 'files') {
      picked.value = picked.value
        .map((file) => ({
          ...file,
          plan: markRaw({
            entries: file.plan.entries.filter((entry) => keep.has(entry)),
            problems: [],
          }),
        }))
        .filter((file) => file.plan.entries.length > 0);
    } else {
      text.value = JSON.stringify(
        unsent.map((entry) => entry.value),
        null,
        2,
      );
    }
    tooManyFiles.value = false;
  }

  async function run() {
    if (count.value === 0 || importing.value || reading.value) return;
    const current = plan.value;
    const split = splitForRun(current.entries);
    let batchPlan: BatchPlan;
    try {
      batchPlan = planBatches(split.now, importSiteParam(site.value));
    } catch {
      // 整理失败（比如嵌套得离谱的内容）：什么都没发，输入原样留着
      finished.value = {
        imported: [],
        skipped: [],
        failure: t('整理要导入的内容时出错了，没有发送'),
        notSent: current.entries.length,
        deferred: 0,
      };
      return;
    }
    const result = await panel.importBatches(batchPlan.batches, site.value);
    if (!result) return;
    const before = [...current.problems, ...batchPlan.oversize].map((problem) => ({
      label: sourceLabel(problem),
      reason: problem.reason,
    }));
    finished.value = {
      imported: result.imported,
      skipped: [...before, ...result.skipped],
      failure: result.failure,
      notSent: result.notSent,
      deferred: split.later.length,
    };
    keepOnly(unsentAfter(split, batchPlan, result));
    // 让旧的计算结果（里面是刚处理过的账号）马上换掉，不等到下次有人读它
    void plan.value;
  }

  function again() {
    finished.value = null;
  }

  defineExpose({
    /** 批量导入对话框在「账号 JSON」里认出了 WorkBuddy 的文件，转过来：和在这里选文件一样处理 */
    addFiles(files: File[]) {
      mode.value = 'files';
      readFiles(files);
    },
    /** 同上，粘贴的内容 */
    addText(value: string) {
      mode.value = 'paste';
      text.value = value;
    },
  });

  function done() {
    panel.closeAdd(true);
    emit('done');
  }

  /** 没发送的不算「跳过」：它们是因为某一批失败没发出去，红色的提示里写着数量和原因 */
  const summary = computed(() =>
    finished.value
      ? importRunSummary(finished.value.imported.length, finished.value.skipped.length)
      : '',
  );
</script>

<template>
  <div class="import">
    <template v-if="!finished">
      <el-radio-group v-model="mode" size="small" :disabled="importing" :aria-label="t('导入方式')">
        <el-radio-button value="files">{{ t('上传文件') }}</el-radio-button>
        <el-radio-button value="paste">{{ t('粘贴 JSON') }}</el-radio-button>
      </el-radio-group>

      <div v-if="mode === 'files'" class="import__files">
        <div
          class="import__drop"
          :class="{ 'is-over': dragging }"
          @dragover.prevent="dragging = true"
          @dragleave.prevent="dragging = false"
          @drop.prevent="onDrop"
        >
          <el-button :loading="reading" :disabled="importing" @click="fileInput?.click()">
            {{ t('选择文件') }}
          </el-button>
          <span class="import__hint">{{
            t('可以多选 .json，或选 WorkBuddy Manager 导出的 accounts.zip；也可以把文件拖到这里')
          }}</span>
          <input
            ref="fileInput"
            type="file"
            multiple
            accept=".json,.zip,application/json,application/zip"
            hidden
            @change="onPick"
          >
        </div>

        <ul v-if="picked.length" class="import__list" :aria-label="t('已选的文件')">
          <li v-for="file in picked" :key="file.id">
            <strong :title="file.name">{{ file.name }}</strong>
            <small>{{ t('{p0} 个账号', { p0: file.plan.entries.length }) }}</small>
            <small v-if="file.plan.problems.length" class="import__problem">{{
              t('{p0} 项不能导入', { p0: file.plan.problems.length })
            }}</small>
            <el-button
              class="import__remove"
              link
              size="small"
              :disabled="importing"
              @click="removeFile(file.id)"
            >
              {{ t('移除') }}
            </el-button>
          </li>
        </ul>
        <el-alert
          v-if="tooManyFiles"
          type="warning"
          show-icon
          :closable="false"
          :title="t('一次最多选 {p0} 个文件，多出来的没有加入', { p0: IMPORT_MAX_FILES })"
        />
      </div>

      <el-form v-else label-position="top" @submit.prevent="run">
        <el-form-item
          :label="t('凭证 JSON')"
          :error="pasteCheck && !pasteCheck.ok ? pasteCheck.error : ''"
        >
          <el-input
            v-model="text"
            type="textarea"
            :rows="8"
            resize="vertical"
            autocomplete="off"
            spellcheck="false"
            :placeholder="
              t('粘贴账号的凭证 JSON：一个对象，或由多个对象组成的数组（带 accounts 数组的对象也行）')
            "
          />
        </el-form-item>
      </el-form>

      <el-form label-position="top" @submit.prevent="run">
        <el-form-item :label="t('站点')">
          <el-select v-model="site" class="import__site" :aria-label="t('站点')">
            <el-option value="auto" :label="t('自动识别')" />
            <el-option v-for="item in SITES" :key="item" :value="item" :label="siteLabel(item)" />
          </el-select>
          <span class="import__site-hint">{{
            t('先按凭证里的 domain 判断；凭证里没写明时，才用这里选的站点')
          }}</span>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="count > 0"
        type="success"
        show-icon
        :closable="false"
        :title="t('识别到 {p0} 个账号', { p0: count })"
      />
      <el-alert
        v-if="deferred > 0"
        type="info"
        show-icon
        :closable="false"
        :title="
          t('一轮最多导入 {p0} 个账号，其余 {p1} 个会留在这里，这一轮导完再点一次导入', {
            p0: IMPORT_MAX_ACCOUNTS,
            p1: deferred,
          })
        "
      />
      <el-alert
        v-for="warning in mode === 'paste' ? (pasteCheck?.warnings ?? []) : []"
        :key="warning"
        type="warning"
        show-icon
        :closable="false"
        :title="warning"
      />
      <ul v-if="problemRows.length" class="import__list is-skipped" :aria-label="t('不能导入的项')">
        <li v-for="(row, position) in problemRows" :key="position">
          <strong>{{ row.label }}</strong>
          <small>{{ row.reason }}</small>
        </li>
      </ul>

      <p class="import__caveat">
        {{
          t(
            '同一个账号只让一边刷新：刷新令牌每次刷新都会换新，WorkBuddy Manager 和这里同时用同一个账号，其中一边的令牌可能失效。搬过来之后，请在 Manager 里把这个账号停用或删除。',
          )
        }}
      </p>

      <div class="import__actions">
        <span v-if="importing" class="import__progress">{{
          t('正在导入 {p0} / {p1}', { p0: panel.importProgress.done, p1: panel.importProgress.total })
        }}</span>
        <el-button
          type="primary"
          :loading="importing"
          :disabled="count === 0 || reading"
          @click="run"
        >
          {{ count > 0 ? t('导入 {p0} 个账号', { p0: count }) : t('导入') }}
        </el-button>
      </div>
    </template>

    <template v-else>
      <el-alert
        :type="finished.imported.length > 0 ? 'success' : 'warning'"
        show-icon
        :closable="false"
        :title="summary"
      />
      <el-alert
        v-if="finished.failure"
        type="error"
        show-icon
        :closable="false"
        :title="finished.failure"
        :description="t('剩下 {p0} 个没有发送，已经留在这里，修好之后可以再导入一次', { p0: finished.notSent })"
      />
      <el-alert
        v-if="finished.deferred > 0"
        type="info"
        show-icon
        :closable="false"
        :title="
          t('还有 {p0} 个账号留在这里（一轮最多导入 {p1} 个），点「继续导入」接着导入', {
            p0: finished.deferred,
            p1: IMPORT_MAX_ACCOUNTS,
          })
        "
      />

      <ul v-if="finished.imported.length" class="import__list" :aria-label="t('已导入的账号')">
        <li v-for="item in finished.imported" :key="item.accountId">
          <strong :title="item.nickname || item.accountId">{{
            item.nickname || item.accountId
          }}</strong>
          <small>{{ siteLabel(item.site) }}</small>
          <el-tag v-if="item.replaced" size="small" type="info" effect="plain">
            {{ t('已更新') }}
          </el-tag>
        </li>
      </ul>

      <ul v-if="finished.skipped.length" class="import__list is-skipped" :aria-label="t('跳过的项')">
        <li v-for="(item, position) in finished.skipped" :key="position">
          <strong>{{ item.label }}</strong>
          <small>{{ item.reason }}</small>
        </li>
      </ul>

      <div class="import__actions">
        <el-button @click="again">{{ t('继续导入') }}</el-button>
        <el-button type="primary" @click="done">{{ t('完成') }}</el-button>
      </div>
    </template>
  </div>
</template>

<style scoped lang="scss">
  .import {
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;

    :deep(.el-form-item) {
      margin-bottom: 14px;
    }

    :deep(.el-textarea__inner) {
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12.5px;
    }

    &__files {
      display: flex;
      flex-direction: column;
      gap: 10px;
      min-width: 0;
    }

    &__drop {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 12px;
      padding: 14px;
      border: 1px dashed var(--el-border-color);
      border-radius: 8px;
      transition:
        border-color 0.15s,
        background-color 0.15s;

      &.is-over {
        background: color-mix(in srgb, var(--el-color-primary) 6%, transparent);
        border-color: var(--el-color-primary);
      }
    }

    &__hint {
      min-width: 0;
      font-size: 12.5px;
      color: var(--kp-text-muted);
      overflow-wrap: anywhere;
    }

    &__site {
      width: min(240px, 100%);
    }

    &__site-hint {
      margin-left: 12px;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__caveat {
      margin: 0;
      font-size: 12px;
      line-height: 1.6;
      color: var(--kp-text-muted);
    }

    &__progress {
      align-self: center;
      font-size: 12.5px;
      color: var(--kp-text-secondary);
    }

    &__problem {
      color: var(--kp-warning);
    }

    &__remove {
      margin-left: auto;
    }

    &__list {
      display: flex;
      flex-direction: column;
      max-height: 220px;
      margin: 0;
      padding: 0;
      overflow-y: auto;
      list-style: none;
      border: 1px solid var(--el-border-color);
      border-radius: 8px;

      li {
        display: flex;
        flex-wrap: wrap;
        align-items: baseline;
        gap: 2px 12px;
        padding: 8px 14px;

        & + li {
          border-top: 1px solid var(--kp-divider);
        }
      }

      strong {
        min-width: 0;
        overflow: hidden;
        font-size: 13.5px;
        font-weight: 600;
        color: var(--kp-text);
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      small {
        min-width: 0;
        font-size: 12.5px;
        color: var(--kp-text-muted);
        overflow-wrap: anywhere;
      }

      &.is-skipped {
        background: color-mix(in srgb, var(--kp-warning) 6%, transparent);

        small {
          color: var(--kp-text-secondary);
        }
      }
    }

    &__actions {
      display: flex;
      flex-wrap: wrap;
      justify-content: flex-end;
      gap: 8px;

      :deep(.el-button + .el-button) {
        margin-left: 0;
      }
    }
  }
</style>
