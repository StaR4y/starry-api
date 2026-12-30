import { defineAsyncComponent, type Component } from 'vue';

/**
 * 控制台自带的插件设置面板。插件在 web/settings.json 里写 `"view": "<名字>"`，
 * 插件设置页就把整页交给这里注册的同名组件；没有对应名字时仍然显示通用表单。
 * 每个面板都收到 `pluginId` 和已读到的 `page`（PluginModuleSettings）。
 */
const panels: Record<string, Component> = {
  'prompt-injection': defineAsyncComponent(() => import('./PromptInjectionPanel.vue')),
};

export function pluginPanelFor(view: string | undefined | null): Component | null {
  return view && Object.hasOwn(panels, view) ? panels[view] : null;
}
