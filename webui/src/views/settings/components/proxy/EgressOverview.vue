<script setup lang="ts">
  /**
   * 出站代理的概览：左边是节点健康（可用占比、按状态分段的条、绑定了节点的账号数），
   * 右边是三个组件：直连代理（后端直接连接，始终可用）、Mihomo（可选组件，可在这里开关）、TLS 组件。
   *
   * Mihomo 有三种状态：未部署（只提示怎么部署）、已部署未启用（可以打开）、已启用（显示控制端和节点加载情况，可以关闭）。
   * 开关只发出 toggle 事件，确认与请求由页面处理；开关的状态始终来自后端返回的目录。
   */
  import { computed } from 'vue';
  import { t } from '@/i18n';
  import type { ProxyCatalog } from '@/api/proxyChannels';
  import { formatNumber } from '@/utils/format';
  import { runtimeFailureMessage } from '@/utils/egressDiagnostics';
  import { formatRelative, nodeStatus, type StatusGroup } from './helpers';

  const props = defineProps<{ catalog: ProxyCatalog; switching?: boolean }>();
  const emit = defineEmits<{ toggle: [enabled: boolean] }>();

  const GROUPS: { key: StatusGroup; label: () => string }[] = [
    { key: 'active', label: () => t('可用') },
    { key: 'pending', label: () => t('待加载') },
    { key: 'abnormal', label: () => t('异常') },
    { key: 'disabled', label: () => t('已停用') },
  ];

  const counts = computed(() => {
    const result: Record<StatusGroup, number> = { active: 0, pending: 0, abnormal: 0, disabled: 0 };
    for (const node of props.catalog.channels) {
      result[nodeStatus(node, props.catalog.mihomoEnabled).group] += 1;
    }
    return result;
  });
  const total = computed(() => props.catalog.channels.length);
  const boundAccounts = computed(() =>
    props.catalog.channels.reduce((sum, node) => sum + node.boundAccounts, 0),
  );
  const directNodes = computed(
    () => props.catalog.channels.filter((node) => node.route === 'DIRECT_PROXY').length,
  );
  const mihomoNodes = computed(
    () => props.catalog.channels.filter((node) => node.route === 'MIHOMO').length,
  );

  const runtime = computed(() => props.catalog.runtime);
  const failure = computed(() => runtimeFailureMessage(runtime.value));

  type Tone = 'on' | 'warn' | 'bad' | 'off';
  const mihomo = computed<{ tone: Tone; state: string }>(() => {
    if (!props.catalog.mihomoAvailable) return { tone: 'off', state: t('未部署') };
    if (!props.catalog.mihomoEnabled) return { tone: 'off', state: t('未启用') };
    if (runtime.value.controllerReachable === false) return { tone: 'bad', state: t('已启用') };
    if (runtime.value.controllerReachable === null || failure.value) {
      return { tone: 'warn', state: t('已启用') };
    }
    return { tone: 'on', state: t('已启用') };
  });
  const controllerText = computed(() => {
    if (runtime.value.controllerReachable === true) return t('控制端可连接');
    if (runtime.value.controllerReachable === false) return t('控制端无法连接');
    return t('尚未检测控制端');
  });
</script>

<template>
  <section class="overview surface-card" :aria-label="t('出站代理概览')">
    <div class="overview__grid">
      <div class="overview__health">
        <span class="overview__label">{{ t('节点健康') }}</span>
        <p class="overview__ratio">
          <strong>{{ formatNumber(counts.active) }}</strong>
          <span>/ {{ formatNumber(total) }} {{ t('可用') }}</span>
        </p>
        <span
          class="health-bar"
          role="img"
          :aria-label="GROUPS.map((group) => `${group.label()} ${counts[group.key]}`).join('，')"
        >
          <template v-for="group in GROUPS" :key="group.key">
            <i
              v-if="counts[group.key] > 0"
              :class="`tone-${group.key}`"
              :style="{ width: `${(counts[group.key] / total) * 100}%` }"
            />
          </template>
        </span>
        <ul class="health-legend">
          <li v-for="group in GROUPS" :key="group.key" :class="`tone-${group.key}`">
            <i />{{ group.label() }} <strong>{{ counts[group.key] }}</strong>
          </li>
        </ul>
        <p class="overview__accounts">
          {{ t('{p0} 个账号绑定了代理节点', { p0: formatNumber(boundAccounts) }) }}
        </p>
      </div>

      <ul class="overview__components">
        <li class="component">
          <i class="component__dot is-on" aria-hidden="true" />
          <div class="component__body">
            <div class="component__head">
              <strong>{{ t('直连代理') }}</strong>
              <span class="component__state">{{ t('始终可用') }}</span>
            </div>
            <p class="component__note">
              {{ t('HTTP / HTTPS / SOCKS5 · {p0} 个节点', { p0: directNodes }) }}
            </p>
          </div>
        </li>

        <li class="component">
          <i class="component__dot" :class="`is-${mihomo.tone}`" aria-hidden="true" />
          <div class="component__body">
            <div class="component__head">
              <strong>Mihomo</strong>
              <span class="component__state">{{ mihomo.state }}</span>
              <el-switch
                v-if="catalog.mihomoAvailable"
                class="component__switch"
                size="small"
                :model-value="catalog.mihomoEnabled"
                :loading="switching"
                :disabled="switching"
                :aria-label="t('启用 Mihomo')"
                @change="emit('toggle', Boolean($event))"
              />
            </div>
            <p v-if="!catalog.mihomoAvailable" class="component__note">
              {{ t('重新运行安装脚本并设置 ENABLE_MIHOMO=true 即可部署，详见文档。') }}
            </p>
            <template v-else-if="catalog.mihomoEnabled">
              <p class="component__note">
                {{ controllerText }} · {{ t('活动节点 {p0}', { p0: runtime.activeNodes }) }} ·
                {{
                  runtime.lastActivatedAt
                    ? t('上次加载 {p0}', { p0: formatRelative(runtime.lastActivatedAt) })
                    : t('尚未加载节点')
                }}
              </p>
              <p v-if="failure" class="component__note is-danger" role="status">
                {{ failure }}
                <span v-if="runtime.lastFailureAt">
                  ({{ formatRelative(runtime.lastFailureAt) }})
                </span>
              </p>
            </template>
            <p v-else class="component__note" :class="{ 'is-warning': mihomoNodes > 0 }">
              {{
                mihomoNodes > 0
                  ? t('启用后，需要 Mihomo 的 {p0} 个节点即可使用。', { p0: mihomoNodes })
                  : t('VLESS、Hysteria2、TUIC 等协议的节点需要它')
              }}
            </p>
          </div>
        </li>

        <li class="component">
          <i
            class="component__dot"
            :class="catalog.tlsEnabled ? 'is-on' : 'is-off'"
            aria-hidden="true"
          />
          <div class="component__body">
            <div class="component__head">
              <strong>{{ t('TLS 组件') }}</strong>
              <span class="component__state">
                {{ catalog.tlsEnabled ? t('已启用') : t('未启用') }}
              </span>
            </div>
            <div v-if="catalog.tlsEnabled && catalog.tlsProfiles.length" class="component__tags">
              <span v-for="profile in catalog.tlsProfiles" :key="profile">{{ profile }}</span>
            </div>
            <p v-else-if="catalog.tlsEnabled" class="component__note">
              {{ t('未提供可选的 TLS 指纹。') }}
            </p>
            <p v-else class="component__note">
              {{ t('Anthropic 账号的 TLS 指纹需要它') }}
            </p>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped lang="scss">
  .overview {
    container: egress-overview / inline-size;
    padding: 0;
    overflow: hidden;

    &__grid {
      display: grid;
      grid-template-columns: minmax(0, 1fr) minmax(0, 1.35fr);
    }

    &__health {
      display: flex;
      flex-direction: column;
      gap: 10px;
      min-width: 0;
      padding: 18px 22px;
    }

    &__label {
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__ratio {
      display: flex;
      align-items: baseline;
      gap: 8px;
      margin: 0;

      strong {
        font-size: 30px;
        font-weight: 700;
        line-height: 1;
        letter-spacing: -0.02em;
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }

      span {
        font-size: 13.5px;
        color: var(--kp-text-secondary);
      }
    }

    &__accounts {
      margin: 0;
      font-size: 12px;
      color: var(--kp-text-muted);
    }

    &__components {
      display: flex;
      flex-direction: column;
      margin: 0;
      padding: 6px 22px;
      list-style: none;
      border-left: 1px solid var(--kp-divider);
      background: color-mix(in srgb, var(--kp-primary) 3%, transparent);
    }
  }

  .health-bar {
    display: flex;
    width: 100%;
    height: 8px;
    overflow: hidden;
    border-radius: 999px;
    background: color-mix(in srgb, var(--kp-text-muted) 16%, transparent);

    i {
      height: 100%;
    }

    i + i {
      border-left: 2px solid var(--kp-surface-strong);
    }
  }

  .health-legend {
    display: flex;
    flex-wrap: wrap;
    gap: 4px 14px;
    margin: 0;
    padding: 0;
    list-style: none;

    li {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-size: 12.5px;
      color: var(--kp-text-secondary);

      strong {
        font-variant-numeric: tabular-nums;
        color: var(--kp-text);
      }
    }

    i {
      width: 8px;
      height: 8px;
      border-radius: 2px;
    }
  }

  .tone-active {
    --health-color: var(--kp-success);
  }

  .tone-pending {
    --health-color: var(--el-color-info);
  }

  .tone-abnormal {
    --health-color: var(--kp-danger);
  }

  .tone-disabled {
    --health-color: color-mix(in srgb, var(--kp-text-muted) 55%, transparent);
  }

  .health-bar i,
  .health-legend i {
    background: var(--health-color);
  }

  .component {
    display: flex;
    gap: 12px;
    min-width: 0;
    padding: 12px 0;

    & + & {
      border-top: 1px solid var(--kp-divider);
    }

    &__dot {
      flex: 0 0 auto;
      width: 9px;
      height: 9px;
      margin-top: 5px;
      border-radius: 50%;
      background: var(--kp-text-muted);

      &.is-on {
        background: var(--kp-success);
        box-shadow: 0 0 0 3px color-mix(in srgb, var(--kp-success) 20%, transparent);
      }

      &.is-warn {
        background: var(--kp-warning);
      }

      &.is-bad {
        background: var(--kp-danger);
      }

      &.is-off {
        background: transparent;
        box-shadow: inset 0 0 0 1.5px var(--kp-text-muted);
      }
    }

    &__body {
      flex: 1 1 auto;
      min-width: 0;
    }

    &__head {
      display: flex;
      align-items: center;
      gap: 10px;
      min-height: 22px;

      strong {
        font-size: 14px;
        color: var(--kp-text);
      }
    }

    &__state {
      margin-left: auto;
      font-size: 12px;
      color: var(--kp-text-secondary);
      white-space: nowrap;
    }

    &__switch {
      flex: 0 0 auto;
    }

    &__note {
      margin: 3px 0 0;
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

    &__tags {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      margin-top: 5px;

      span {
        padding: 1px 7px;
        border-radius: 5px;
        font-family: var(
          --el-font-family-monospace,
          ui-monospace,
          SFMono-Regular,
          Menlo,
          monospace
        );
        font-size: 11.5px;
        color: var(--kp-text-secondary);
        background: color-mix(in srgb, var(--kp-text-muted) 12%, transparent);
      }
    }
  }

  @container egress-overview (max-width: 640px) {
    .overview__grid {
      grid-template-columns: minmax(0, 1fr);
    }

    .overview__components {
      border-left: 0;
      border-top: 1px solid var(--kp-divider);
    }
  }
</style>
