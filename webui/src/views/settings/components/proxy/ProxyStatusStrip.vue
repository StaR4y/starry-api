<script setup lang="ts">
  /**
   * 出站代理页顶部的状态条：直连代理、Mihomo 组件与 TLS 组件各占一格。
   * Mihomo 有三种状态：未部署（只提示如何部署）、已部署未启用（可在这里启用）、已启用（显示健康状况，可关闭）。
   * 开关只发出 toggle 事件，确认与请求由页面处理；开关的状态始终来自后端返回的目录。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { ProxyCatalog } from '@/api/proxyChannels';
  import { runtimeFailureMessage } from '@/utils/egressDiagnostics';
  import { formatRelative } from './helpers';

  const props = defineProps<{ catalog: ProxyCatalog; switching?: boolean }>();
  const emit = defineEmits<{ toggle: [enabled: boolean] }>();

  const runtime = computed(() => props.catalog.runtime);
  const failure = computed(() => runtimeFailureMessage(runtime.value));
  /** 需要 Mihomo 的节点数；组件未启用时这些节点都不能使用 */
  const mihomoNodes = computed(
    () => props.catalog.channels.filter((node) => node.route === 'MIHOMO').length,
  );
  /** 不需要 Mihomo、由后端直接连接的节点数 */
  const directNodes = computed(
    () => props.catalog.channels.filter((node) => node.route === 'DIRECT_PROXY').length,
  );

  type Tone = 'on' | 'warn' | 'bad' | 'off';
  const mihomoState = computed(() => {
    if (!props.catalog.mihomoAvailable) return t('未部署');
    return props.catalog.mihomoEnabled ? t('已启用') : t('未启用');
  });
  const mihomoTone = computed<Tone>(() => {
    if (!props.catalog.mihomoEnabled) return 'off';
    if (runtime.value.controllerReachable === false) return 'bad';
    if (runtime.value.controllerReachable === null || failure.value) return 'warn';
    return 'on';
  });
  const controllerText = computed(() => {
    if (runtime.value.controllerReachable === true) return t('控制端可连接');
    if (runtime.value.controllerReachable === false) return t('控制端无法连接');
    return t('尚未检测控制端');
  });
</script>

<template>
  <section class="status-wrap" :aria-label="t('出站代理组件状态')">
    <div class="status-strip">
      <div class="status-cell surface-card">
        <div class="status-cell__head">
          <i class="status-dot is-on" aria-hidden="true" />
          <strong>{{ t('直连代理') }}</strong>
          <span class="status-cell__state">{{ t('始终可用') }}</span>
        </div>
        <p class="status-cell__note">
          {{ t('HTTP / HTTPS / SOCKS5 · {p0} 个节点', { p0: directNodes }) }}
        </p>
      </div>

      <div class="status-cell status-cell--mihomo surface-card">
        <div class="status-cell__head">
          <i class="status-dot" :class="`is-${mihomoTone}`" aria-hidden="true" />
          <strong>Mihomo</strong>
          <span class="status-cell__control">
            <span class="status-cell__state">{{ mihomoState }}</span>
            <el-switch
              v-if="catalog.mihomoAvailable"
              :model-value="catalog.mihomoEnabled"
              :loading="switching"
              :disabled="switching"
              :aria-label="t('启用 Mihomo')"
              @change="emit('toggle', Boolean($event))"
            />
          </span>
        </div>
        <template v-if="!catalog.mihomoAvailable">
          <p class="status-cell__note">
            {{ t('重新运行安装脚本并设置 ENABLE_MIHOMO=true 即可部署，详见文档。') }}
          </p>
        </template>
        <template v-else-if="catalog.mihomoEnabled">
          <p class="status-cell__note">
            {{ controllerText }} · {{ t('活动节点 {p0}', { p0: runtime.activeNodes }) }} ·
            {{
              runtime.lastActivatedAt
                ? t('上次加载 {p0}', { p0: formatRelative(runtime.lastActivatedAt) })
                : t('尚未加载节点')
            }}
          </p>
          <p v-if="failure" class="status-cell__note is-danger" role="status">
            {{ failure }}
            <span v-if="runtime.lastFailureAt" class="status-cell__time">
              ({{ formatRelative(runtime.lastFailureAt) }})
            </span>
          </p>
        </template>
        <p v-else class="status-cell__note" :class="{ 'is-warning': mihomoNodes > 0 }">
          {{
            mihomoNodes > 0
              ? t('启用后，需要 Mihomo 的 {p0} 个节点即可使用。', { p0: mihomoNodes })
              : t('启用后，VLESS、Hysteria2、TUIC 等需要 Mihomo 的节点即可使用。')
          }}
        </p>
      </div>

      <div class="status-cell surface-card">
        <div class="status-cell__head">
          <i
            class="status-dot"
            :class="catalog.tlsEnabled ? 'is-on' : 'is-off'"
            aria-hidden="true"
          />
          <strong>{{ t('TLS 组件') }}</strong>
          <span class="status-cell__state">
            {{ catalog.tlsEnabled ? t('已启用') : t('未启用') }}
          </span>
        </div>
        <div v-if="catalog.tlsEnabled && catalog.tlsProfiles.length" class="status-cell__tags">
          <el-tag v-for="profile in catalog.tlsProfiles" :key="profile" size="small" effect="plain">
            {{ profile }}
          </el-tag>
        </div>
        <p v-else-if="catalog.tlsEnabled" class="status-cell__note">
          {{ t('未提供可选的 TLS 指纹。') }}
        </p>
        <p v-else class="status-cell__note">
          {{ t('Anthropic 账号的 TLS 指纹需要启用 TLS 组件。') }}
        </p>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .status-wrap {
    container-type: inline-size;
  }

  .status-strip {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 2fr) minmax(0, 1fr);
    gap: 12px;
  }

  /* 容器较窄时 Mihomo 独占一行并排到最前，其余两格并排；再窄则逐格堆叠 */
  @container (max-width: 560px) {
    .status-strip {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    .status-cell--mihomo {
      grid-column: 1 / -1;
      order: -1;
    }
  }

  @container (max-width: 400px) {
    .status-strip {
      grid-template-columns: minmax(0, 1fr);
    }
  }

  .status-cell {
    display: flex;
    flex-direction: column;
    gap: 6px;
    min-width: 0;
    padding: 12px 14px;

    &__head {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 2px 8px;
      min-width: 0;

      strong {
        font-size: 14px;
        color: var(--kp-text);
      }
    }

    &__control {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      margin-left: auto;
    }

    &__state {
      margin-left: auto;
      font-size: 12px;
      color: var(--kp-text-secondary);
      white-space: nowrap;
    }

    &__note {
      margin: 0;
      font-size: 12px;
      line-height: 1.5;
      color: var(--kp-text-muted);
      overflow-wrap: anywhere;

      &.is-warning {
        color: var(--el-color-warning);
      }

      &.is-danger {
        color: var(--el-color-danger);
      }
    }

    &__time {
      white-space: nowrap;
      opacity: 0.8;
    }

    &__tags {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
  }

  .status-dot {
    flex: 0 0 auto;
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--kp-text-muted);

    &.is-on {
      background: var(--kp-success);
    }

    &.is-warn {
      background: var(--kp-warning);
    }

    &.is-bad {
      background: var(--kp-danger);
    }
  }
</style>
