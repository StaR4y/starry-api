import { t } from './index';

/**
 * 后端的说明是中文，整句就是翻译的键。带变量的句子查不到键，要先按这里的样子认出变量。
 * 只有插件系统的；tests/pluginConsole.test.mjs 核对后端确实还这样写、英文也都有。
 */
export const SERVER_TEMPLATES = [
  '插件操作失败（{p0}），请检查插件兼容性与运行日志',
  '宿主没能完成这次插件操作（{p0}），请检查数据库、磁盘与运行日志',
  '插件元数据无效: {p0}',
  '插件的 Plugin-Requires 与宿主的插件系统版本 {p0} 不符',
  '插件的设置页没有这一项：{p0}',
  '不支持的筛选条件：{p0}',
  '{p0}：需要 true 或 false',
  '{p0}：需要数字',
  '{p0}：超出允许范围',
  '{p0}：不是可选的值',
  '{p0}：需要模型 ID 列表，最多 {p1} 个',
  '{p0}：模型 ID 无效',
  '{p0}：需要不超过 {p1} 字的文本',
] as const;

const patterns = SERVER_TEMPLATES.map((template) => ({
  template,
  pattern: new RegExp(
    `^${template
      .split(/\{p\d\}/)
      .map((fixed) => fixed.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&'))
      .join('([^]+?)')}$`,
  ),
}));

/** 后端给的说明，译成界面的语言；认不出的原样显示 */
export function serverText(message: string): string {
  const whole = t(message);
  if (whole !== message) return whole;
  for (const { template, pattern } of patterns) {
    const found = pattern.exec(message);
    if (found) return t(template, { p0: found[1], p1: found[2] });
  }
  return message;
}
