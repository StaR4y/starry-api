import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { test } from 'node:test';
import { transform } from 'esbuild';

const { code } = await transform(readFileSync('src/utils/webLink.ts', 'utf8'), { loader: 'ts', format: 'esm' });
const { webHost, webLink } = await import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}`);

test('a link from remote data is used only when it is an absolute http(s) address without credentials', () => {
  assert.equal(webLink('https://aihot.news/daily/2026-11-03'), 'https://aihot.news/daily/2026-11-03');
  assert.equal(webLink('  http://example.com/a?b=c  '), 'http://example.com/a?b=c');
  for (const unsafe of [
    'javascript:alert(1)',
    'data:text/html,<script>alert(1)</script>',
    'vbscript:msgbox(1)',
    '//example.com/relative',
    '/relative/path',
    'https://user:secret@example.com/',
    'https://example.com/"onmouseover="alert(1)',
    'https://example.com/a b',
    'https://',
    '',
    '   ',
    null,
    undefined,
  ]) {
    assert.equal(webLink(unsafe), null, String(unsafe));
  }
});

test('the text of a link is its host without a leading www', () => {
  assert.equal(webHost('https://www.programbench.com/leaderboard'), 'programbench.com');
  assert.equal(webHost('https://aihot.news/x'), 'aihot.news');
});

test('every link of the console to the docs names a file in docs/ and a heading that file has', () => {
  // GitHub makes the anchor of a heading by lower-casing it, dropping punctuation and turning spaces into hyphens.
  const anchorsOf = (file) => {
    const seen = new Map();
    const anchors = new Set();
    for (const line of readFileSync(`../docs/${file}`, 'utf8').split('\n')) {
      const heading = /^#{1,6} (.+)$/.exec(line);
      if (!heading) continue;
      const slug = heading[1].toLowerCase().replace(/[^\p{L}\p{M}\p{N}\p{Pc} -]/gu, '').replace(/ /g, '-');
      const count = seen.get(slug) ?? 0;
      seen.set(slug, count + 1);
      anchors.add(count ? `${slug}-${count}` : slug);
    }
    return anchors;
  };
  const calls = [];
  for (const name of readdirSync('src', { recursive: true })) {
    if (!/\.(vue|ts)$/.test(name)) continue;
    const source = readFileSync(`src/${name}`, 'utf8');
    for (const match of source.matchAll(/docsLink\(\s*'([^']+)'(?:\s*,\s*'([^']*)')?\s*\)/g)) {
      calls.push({ where: name, file: match[1], anchor: match[2] });
    }
  }
  assert.ok(calls.length >= 2, 'the pages that link to the docs');
  for (const { where, file, anchor } of calls) {
    assert.ok(existsSync(`../docs/${file}`), `${where}: docs/${file}`);
    if (anchor) assert.ok(anchorsOf(file).has(anchor), `${where}: docs/${file}#${anchor}`);
  }
});
