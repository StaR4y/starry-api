/**
 * 运维文档在仓库的 docs/ 下。控制台的「说明」链接打开上游仓库 main 分支上的那一份，锚点是 GitHub 给标题生成的那个。
 */
import { DEFAULT_SOURCE_URL } from './sourceCode';

export function docsLink(file: string, anchor?: string): string {
  const page = `${DEFAULT_SOURCE_URL}/blob/main/docs/${file}`;
  return anchor ? `${page}#${anchor}` : page;
}
