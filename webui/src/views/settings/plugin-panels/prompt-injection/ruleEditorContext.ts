import { inject, provide, type ComputedRef, type InjectionKey, type Ref } from 'vue';
import type {
  InjectionLimits,
  InjectionRule,
  InjectionTemplate,
  InjectionTemplateSummary,
  InjectionVariable,
} from '@/api/promptInjection';
import type { ApiKey } from '@/types/api';
import type { ModelOption } from './promptInjectionMeta';

/**
 * 规则编辑器各页共用的上下文：正在编辑的表单（编辑器持有，各页直接改它）、字段错误，以及候选项
 * （模板、变量、模型、API Key）。用注入而不是 props，是因为各页要改的是嵌套字段，不是把表单整个换掉。
 */
export interface RuleEditorContext {
  form: Ref<InjectionRule>;
  /** 字段路径 → 原因，来自本地校验和插件的返回 */
  errors: Ref<Record<string, string>>;
  limits: ComputedRef<InjectionLimits>;
  templates: ComputedRef<InjectionTemplateSummary[]>;
  variables: ComputedRef<InjectionVariable[]>;
  models: Ref<ModelOption[]>;
  keys: Ref<ApiKey[]>;
  keyLabel: (keyId: string) => string;
  timezone: ComputedRef<string>;
  /** 读模板正文（带缓存），内容页预览用 */
  template: (id: string) => Promise<InjectionTemplate | null>;
}

const KEY: InjectionKey<RuleEditorContext> = Symbol('prompt-injection-rule-editor');

export function provideRuleEditor(context: RuleEditorContext) {
  provide(KEY, context);
}

export function useRuleEditor(): RuleEditorContext {
  const context = inject(KEY);
  if (!context) throw new Error('rule editor context is not provided');
  return context;
}
