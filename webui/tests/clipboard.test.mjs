import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { JSDOM } from 'jsdom';
import ts from 'typescript';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const clipboardSrc = fs.readFileSync(path.resolve(__dirname, '../src/utils/clipboard.ts'), 'utf8');
const transpiled = ts.transpileModule(clipboardSrc, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
}).outputText;

async function loadClipboardModule() {
  const dataUrl = `data:text/javascript;base64,${Buffer.from(transpiled, 'utf8').toString('base64')}`;
  return import(dataUrl);
}

test('clipboard falls back to execCommand inside active Element Plus dialog on non-HTTPS origin', async () => {
  const dom = new JSDOM(
    '<!doctype html><body><div class="el-dialog"><button id="copy-btn">Copy</button></div></body>',
    { url: 'http://192.168.1.10:8080/' },
  );
  const { window } = dom;
  const { document } = window;
  const dialog = document.querySelector('.el-dialog');
  const btn = document.getElementById('copy-btn');
  btn.focus();

  let copiedValue = '';
  let mountedInsideDialog = false;
  document.execCommand = (cmd) => {
    assert.equal(cmd, 'copy');
    const textarea = dialog.querySelector('textarea');
    mountedInsideDialog = textarea !== null;
    copiedValue = textarea?.value ?? '';
    return true;
  };

  const prevWindow = globalThis.window;
  const prevDocument = globalThis.document;
  const prevNavigator = globalThis.navigator;
  const prevHTMLElement = globalThis.HTMLElement;
  Object.defineProperty(globalThis, 'window', { value: window, configurable: true });
  Object.defineProperty(globalThis, 'document', { value: document, configurable: true });
  Object.defineProperty(globalThis, 'navigator', { value: {}, configurable: true });
  Object.defineProperty(globalThis, 'HTMLElement', { value: window.HTMLElement, configurable: true });
  try {
    const { copyText } = await loadClipboardModule();
    await copyText('sk-test-secret-key-123');
    assert.equal(mountedInsideDialog, true, 'fallback textarea must mount inside active dialog to avoid focus trap');
    assert.equal(copiedValue, 'sk-test-secret-key-123');
    assert.equal(dialog.querySelector('textarea'), null, 'temporary textarea must be cleaned up');
  } finally {
    Object.defineProperty(globalThis, 'window', { value: prevWindow, configurable: true });
    Object.defineProperty(globalThis, 'document', { value: prevDocument, configurable: true });
    Object.defineProperty(globalThis, 'navigator', { value: prevNavigator, configurable: true });
    Object.defineProperty(globalThis, 'HTMLElement', { value: prevHTMLElement, configurable: true });
    dom.window.close();
  }
});

test('clipboard falls back when navigator.clipboard.writeText rejects even in secure context', async () => {
  const dom = new JSDOM('<!doctype html><body></body>', { url: 'https://api.example.com/' });
  const { window } = dom;
  const { document } = window;
  Object.defineProperty(window, 'isSecureContext', { value: true, configurable: true });

  let fallbackUsed = false;
  document.execCommand = (cmd) => {
    if (cmd === 'copy') {
      fallbackUsed = true;
      return true;
    }
    return false;
  };

  const prevWindow = globalThis.window;
  const prevDocument = globalThis.document;
  const prevNavigator = globalThis.navigator;
  const prevHTMLElement = globalThis.HTMLElement;
  Object.defineProperty(globalThis, 'window', { value: window, configurable: true });
  Object.defineProperty(globalThis, 'document', { value: document, configurable: true });
  Object.defineProperty(globalThis, 'navigator', {
    value: { clipboard: { writeText: async () => { throw new Error('NotAllowedError'); } } },
    configurable: true,
  });
  Object.defineProperty(globalThis, 'HTMLElement', { value: window.HTMLElement, configurable: true });
  try {
    const { copyText } = await loadClipboardModule();
    await copyText('gpt-5.3-codex');
    assert.equal(fallbackUsed, true);
  } finally {
    Object.defineProperty(globalThis, 'window', { value: prevWindow, configurable: true });
    Object.defineProperty(globalThis, 'document', { value: prevDocument, configurable: true });
    Object.defineProperty(globalThis, 'navigator', { value: prevNavigator, configurable: true });
    Object.defineProperty(globalThis, 'HTMLElement', { value: prevHTMLElement, configurable: true });
    dom.window.close();
  }
});

test('clipboard falls back to last visible dialog when activeElement is body and preserves scroll', async () => {
  const dom = new JSDOM(
    '<!doctype html><body>' +
      '<div class="el-overlay" style="display:none"><div class="el-dialog" id="hidden-dialog"></div></div>' +
      '<div class="el-overlay-dialog" id="scroller"><div class="el-dialog" id="visible-dialog"><button id="copy-btn">Copy</button></div></div>' +
      '</body>',
    { url: 'http://192.168.1.10:8080/' },
  );
  const { window } = dom;
  const { document } = window;
  const scroller = document.getElementById('scroller');
  const visibleDialog = document.getElementById('visible-dialog');
  scroller.scrollTop = 320;
  let scrollRestoredTo = null;
  window.scrollTo = (x, y) => {
    scrollRestoredTo = [x, y];
  };
  let currentWindowY = 240;
  Object.defineProperty(window, 'scrollX', { get: () => 0, configurable: true });
  Object.defineProperty(window, 'scrollY', { get: () => currentWindowY, configurable: true });

  // Simulate Safari leaving activeElement on body after clicking a button inside a visible dialog.
  document.body.focus();
  let mountedInVisible = false;
  document.execCommand = (cmd) => {
    assert.equal(cmd, 'copy');
    mountedInVisible = visibleDialog.querySelector('textarea') !== null;
    // Simulate browser jumping scroll to top during focus/select.
    scroller.scrollTop = 0;
    currentWindowY = 0;
    return true;
  };

  const prevWindow = globalThis.window;
  const prevDocument = globalThis.document;
  const prevNavigator = globalThis.navigator;
  const prevHTMLElement = globalThis.HTMLElement;
  Object.defineProperty(globalThis, 'window', { value: window, configurable: true });
  Object.defineProperty(globalThis, 'document', { value: document, configurable: true });
  Object.defineProperty(globalThis, 'navigator', { value: { userAgent: 'Safari/605.1.15' }, configurable: true });
  Object.defineProperty(globalThis, 'HTMLElement', { value: window.HTMLElement, configurable: true });
  try {
    const { copyText } = await loadClipboardModule();
    await copyText('sk-safari-scroll-test');
    assert.equal(mountedInVisible, true, 'must mount inside visible dialog even when activeElement is body');
    assert.equal(scroller.scrollTop, 320, 'ancestor dialog scroll position must be restored');
    assert.deepEqual(scrollRestoredTo, [0, 240], 'window scroll position must be restored');
  } finally {
    Object.defineProperty(globalThis, 'window', { value: prevWindow, configurable: true });
    Object.defineProperty(globalThis, 'document', { value: prevDocument, configurable: true });
    Object.defineProperty(globalThis, 'navigator', { value: prevNavigator, configurable: true });
    Object.defineProperty(globalThis, 'HTMLElement', { value: prevHTMLElement, configurable: true });
    dom.window.close();
  }
});

test('no view bypasses src/utils/clipboard with raw navigator.clipboard.writeText', () => {
  const viewsDir = path.resolve(__dirname, '../src/views');
  const violations = [];
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (/\.(vue|ts)$/.test(entry.name)) {
        const text = fs.readFileSync(full, 'utf8');
        if (text.includes('navigator.clipboard')) {
          violations.push(path.relative(viewsDir, full));
        }
      }
    }
  }
  walk(viewsDir);
  assert.deepEqual(violations, []);
});
