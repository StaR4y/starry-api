/**
 * 排版 JSON，只动空白：大整数、`1.0`、转义的写法、重复的键都和原文一样。
 * 先 parse 再 stringify 不行：1234567890123456789 会变成 1234567890123456800，一保存就改掉了没碰过的配置。
 * 不是有效的 JSON 就原样返回。
 */
export function prettyJson(json: string): string {
  try {
    JSON.parse(json);
  } catch {
    return json;
  }
  const tokens = json.match(/"[^"\\]*(?:\\.[^"\\]*)*"|[{}[\],:]|[^\s{}[\],:"]+/g) ?? [];
  let depth = 0;
  let text = '';
  const newLine = () => `\n${'  '.repeat(depth)}`;
  tokens.forEach((token, index) => {
    if (token === '{' || token === '[') {
      depth += 1;
      text += token;
      if (!['}', ']'].includes(tokens[index + 1])) text += newLine();
    } else if (token === '}' || token === ']') {
      depth -= 1;
      if (!['{', '['].includes(tokens[index - 1])) text += newLine();
      text += token;
    } else if (token === ',') {
      text += `,${newLine()}`;
    } else {
      text += token === ':' ? ': ' : token;
    }
  });
  return text;
}
