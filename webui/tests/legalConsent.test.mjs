import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { build, transform } from 'esbuild';
import { compileScript, parse } from '@vue/compiler-sfc';
import { JSDOM } from 'jsdom';

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'https://test.example' });
globalThis.window = dom.window;
globalThis.document = dom.window.document;
globalThis.localStorage = dom.window.localStorage;
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });
// What Vue's DOM renderer reaches for while patching elements.
for (const name of ['Element', 'HTMLElement', 'SVGElement', 'Node', 'Event', 'MouseEvent']) globalThis[name] = dom.window[name];

// Single-file components compile without Vite: script setup with its template inlined, styles left out. The API, the
// HTTP helpers, the router and Element Plus are stand-ins: the test drives the stores and reads what the dialog renders.
const stubs = {
  // The agreements are served as the server serves them: the files in docs/legal, with the SHA-256 of their text.
  '@/api': `
    import { readFileSync } from 'node:fs';
    import { createHash } from 'node:crypto';
    export const calls = { accept: 0, accepted: [], agreements: [] };
    export function agreementOf(kind, locale) {
      const english = locale.startsWith('en');
      const file = (kind === 'deployment' ? 'DEPLOYMENT_AGREEMENT' : 'PLUGIN_AGREEMENT') + (english ? '.en' : '') + '.md';
      const markdown = readFileSync('../docs/legal/' + file, 'utf8');
      return {
        kind, locale: english ? 'en-US' : 'zh-CN', version: /starry-agreement: \\w+ ([\\d.]+)/.exec(markdown)[1],
        title: /^# (.+)$/m.exec(markdown)[1], markdown, sha256: createHash('sha256').update(markdown).digest('hex'),
      };
    }
    export const appearanceApi = { public: async () => ({}) };
    export const authApi = {
      legalAgreement: async (kind, locale) => { calls.agreements.push([kind, locale]); return agreementOf(kind, locale); },
      acceptLegalConsent: async (agreement) => {
        calls.accept += 1; calls.accepted.push(agreement); return { root: true, legalConsentRequired: false };
      },
      logout: async () => {},
    };`,
  '@/utils/http': `
    export class ApiError extends Error { constructor(code, message) { super(message); this.code = code; } }
    export const getStoredToken = () => null;
    export const setStoredToken = () => {};`,
  'vue-router': `export const pushed = []; export const useRouter = () => ({ push: async (to) => { pushed.push(to); } });`,
  'element-plus': `export const ElMessage = { error: () => {} };`,
};
const singleFileComponents = {
  name: 'single-file-components',
  setup(b) {
    b.onResolve({ filter: /^(@\/api|@\/utils\/http|vue-router|element-plus)$/ }, (args) => ({ path: args.path, namespace: 'stub' }));
    b.onLoad({ filter: /.*/, namespace: 'stub' }, (args) => ({ contents: stubs[args.path], loader: 'js' }));
    b.onLoad({ filter: /\.vue$/ }, async (args) => {
      const { descriptor } = parse(readFileSync(args.path, 'utf8'), { filename: args.path });
      const script = compileScript(descriptor, { id: 'test', inlineTemplate: true });
      const { code } = await transform(script.content, { loader: 'ts' });
      return { contents: code, loader: 'js', resolveDir: path.dirname(args.path) };
    });
  },
};
const compiled = await build({
  stdin: {
    contents: `
      export { createApp, h, nextTick } from 'vue';
      export { createPinia, setActivePinia } from 'pinia';
      export { default as LegalConsentDialog } from './src/components/LegalConsentDialog.vue';
      export { DEFAULT_APPEARANCE, useAppearanceStore } from './src/stores/appearance';
      export { useAuthStore } from './src/stores/auth';
      export { agreementOf, calls } from '@/api';
      export { pushed } from 'vue-router';
      export * from './src/utils/sourceCode';
      export { setLocale } from './src/i18n';`,
    resolveDir: process.cwd(),
    loader: 'ts',
  },
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  alias: { '@': path.resolve('src') },
  plugins: [singleFileComponents],
  define: { 'process.env.NODE_ENV': '"production"' },
});
const app = await import(`data:text/javascript;base64,${Buffer.from(compiled.outputFiles[0].text).toString('base64')}`);
const english = JSON.parse(readFileSync('src/i18n/en.json', 'utf8'));
const read = (file) => readFileSync(path.resolve('..', file), 'utf8');
const THIRD_PARTY_NOTICES_FILE = 'THIRD-PARTY-NOTICES.txt';

// Element Plus registers these globally in the real build; this dialog shows only while it is open, with its footer.
const Dialog = {
  props: ['modelValue', 'title'],
  setup(props, { slots }) {
    return () => (props.modelValue
      ? app.h('div', { class: 'dialog' }, [app.h('h2', props.title), slots.default?.(), app.h('footer', slots.footer?.())])
      : null);
  },
};
const Button = {
  props: ['disabled'],
  emits: ['click'],
  setup(props, { slots, emit, attrs }) {
    return () => app.h('button', { ...attrs, disabled: props.disabled, onClick: () => emit('click') }, slots.default?.());
  },
};
const Checkbox = {
  props: ['modelValue', 'disabled'],
  emits: ['update:modelValue'],
  setup(props, { slots, emit, attrs }) {
    return () => app.h('label', attrs, [
      app.h('input', {
        type: 'checkbox', checked: props.modelValue, disabled: props.disabled,
        onChange: (event) => emit('update:modelValue', event.target.checked),
      }),
      slots.default?.(),
    ]);
  },
};
/** Lets the agreement load: the request, the lazily loaded Markdown renderer and the render that follows. */
async function settle() {
  for (let i = 0; i < 6; i += 1) {
    await new Promise((resolve) => setTimeout(resolve, 0));
    await app.nextTick();
  }
}
function tick(host) {
  const box = host.querySelector('[data-test="consent-check"] input');
  box.checked = true;
  box.dispatchEvent(new window.Event('change'));
}

/** Mounts the dialog for an administrator with the given permissions; sourceUrl is what the server's appearance says. */
async function mountDialog({ sourceUrl, permissions = { root: true, legalConsentRequired: true }, role = 'ADMIN' } = {}) {
  const pinia = app.createPinia();
  app.setActivePinia(pinia);
  app.useAppearanceStore().replace({ ...app.DEFAULT_APPEARANCE, sourceUrl });
  const auth = app.useAuthStore();
  auth.$patch({ token: 'session', user: { role }, permissions, permissionsToken: 'session' });
  const host = document.createElement('div');
  document.body.append(host);
  const vue = app.createApp(app.LegalConsentDialog);
  vue.use(pinia);
  vue.component('ElDialog', Dialog);
  vue.component('ElButton', Button);
  vue.component('ElCheckbox', Checkbox);
  vue.mount(host);
  await settle();
  return { host, auth };
}

test('Root of a new deployment is shown the licence, the operator\'s source, the third-party notices and the deployment agreement, in both languages', async () => {
  app.setLocale('zh-CN');
  const { host } = await mountDialog({ sourceUrl: 'https://git.example.com/me/starry-api-fork' });
  const link = (name) => host.querySelector(`[data-test="${name}"]`);

  assert.equal(host.querySelector('.dialog h2').textContent, '许可条款与部署协议');
  assert.match(link('consent-intro').textContent, /^\s*使用本软件前，请完整阅读下面的《部署与运营协议》。/);
  assert.equal(link('license-link').textContent.trim(), 'AGPL-3.0-only');
  assert.equal(link('license-link').getAttribute('href'), 'https://www.gnu.org/licenses/agpl-3.0.html');
  assert.equal(link('source-link').textContent.trim(), 'https://git.example.com/me/starry-api-fork');
  assert.equal(link('source-link').getAttribute('href'), 'https://git.example.com/me/starry-api-fork');
  assert.equal(link('notices-link').getAttribute('href'), './THIRD-PARTY-NOTICES.txt');
  assert.equal(link('notices-link').textContent.trim(), THIRD_PARTY_NOTICES_FILE);
  assert.equal(link('consent-accept').textContent.trim(), '同意并继续');
  assert.equal(link('consent-decline').textContent.trim(), '不同意并退出');
  // The whole agreement, as the server sends it, with its bold terms and without the version marker.
  const body = link('agreement-body');
  assert.equal(body.querySelector('h1').textContent, 'Starry API 部署与运营协议');
  assert.ok([...body.querySelectorAll('strong')].some((bold) => bold.textContent.startsWith('你是你的部署及其全部服务的唯一运营者和责任主体。')));
  assert.ok(!body.textContent.includes('starry-agreement'));
  // A link to the other agreement goes to the docs in the repository, not to a path the console does not serve.
  assert.ok([...body.querySelectorAll('a')].some((a) => a.getAttribute('href') === 'https://github.com/StaR4y/starry-api/blob/main/docs/legal/PLUGIN_AGREEMENT.md'));
  assert.deepEqual(app.calls.agreements.at(-1), ['deployment', 'zh-CN']);

  app.setLocale('en-US');
  await settle();
  assert.equal(host.querySelector('.dialog h2').textContent, 'License Terms and Deployment Agreement');
  assert.equal(link('consent-accept').textContent.trim(), 'Agree and continue');
  assert.equal(link('consent-decline').textContent.trim(), 'Decline and sign out');
  assert.match(link('consent-intro').textContent, /^\s*Before using this software/);
  assert.deepEqual(app.calls.agreements.at(-1), ['deployment', 'en-US']);
  assert.equal(link('agreement-body').querySelector('h1').textContent, 'Starry API Deployment and Operation Agreement');
  for (const anchor of host.querySelectorAll('a')) {
    assert.equal(anchor.getAttribute('target'), '_blank');
    assert.match(anchor.getAttribute('rel'), /noopener/);
  }
  app.setLocale('zh-CN');
});

test('the dialog asks Root only, only until Root agrees, and cannot be dismissed otherwise', async () => {
  for (const [permissions, role] of [[{ root: false, legalConsentRequired: false }, 'ADMIN'],
    [{ root: true, legalConsentRequired: false }, 'ADMIN'], [{ root: true, legalConsentRequired: true }, 'USER']]) {
    const { host } = await mountDialog({ permissions, role });
    assert.equal(host.querySelector('.dialog'), null, JSON.stringify({ permissions, role }));
  }

  app.setLocale('zh-CN');
  const { host, auth } = await mountDialog();
  assert.ok(host.querySelector('.dialog'));
  const before = app.calls.accept;
  // Agreeing needs the box ticked; the box is open once the agreement has been read to the end (here it fits at once).
  assert.equal(host.querySelector('[data-test="consent-accept"]').disabled, true);
  host.querySelector('[data-test="consent-accept"]').click();
  await settle();
  assert.equal(app.calls.accept, before);
  assert.equal(host.querySelector('[data-test="consent-check"] input').disabled, false);
  tick(host);
  await app.nextTick();
  assert.equal(host.querySelector('[data-test="consent-accept"]').disabled, false);
  host.querySelector('[data-test="consent-accept"]').click();
  await settle();
  assert.equal(app.calls.accept, before + 1);
  // The consent quotes the text that was shown, which the server checks and records.
  const shown = app.agreementOf('deployment', 'zh-CN');
  assert.deepEqual(app.calls.accepted.at(-1), { version: shown.version, locale: 'zh-CN', sha256: shown.sha256 });
  assert.equal(auth.legalConsentRequired, false);
  assert.equal(host.querySelector('.dialog'), null);

  // Not agreeing leaves one way out: signing out.
  const second = await mountDialog();
  second.host.querySelector('[data-test="consent-decline"]').click();
  await app.nextTick();
  assert.equal(second.auth.token, null);
  assert.deepEqual(app.pushed.at(-1), { name: 'login' });

  const dialog = readFileSync('src/components/LegalConsentDialog.vue', 'utf8');
  for (const locked of [':show-close="false"', ':close-on-click-modal="false"', ':close-on-press-escape="false"']) {
    assert.ok(dialog.includes(locked), `the dialog must not close by itself: ${locked}`);
  }
});

test('the source link is the upstream project until the server says otherwise, and never an unusable address', async () => {
  const defaultUrl = 'https://github.com/StaR4y/starry-api';
  const sourceHref = async (sourceUrl) =>
    (await mountDialog({ sourceUrl })).host.querySelector('[data-test="source-link"]').getAttribute('href');
  assert.equal(app.DEFAULT_SOURCE_URL, defaultUrl);
  assert.equal(await sourceHref(undefined), defaultUrl);
  for (const unusable of ['', '  ', 'javascript:alert(1)', 'data:text/html,x', 'ftp://example.com/x', 'example.com/x', '//example.com/x',
    'https://user:secret@example.com/x', 'https://example.com/a b', 'https://example.com/"x', 'not a url']) {
    assert.equal(app.resolveSourceUrl(unusable), defaultUrl, unusable);
    assert.equal(await sourceHref(unusable), defaultUrl, unusable);
  }
  assert.equal(app.resolveSourceUrl(' http://git.internal:3000/team/starry-api?ref=prod '), 'http://git.internal:3000/team/starry-api?ref=prod');

  // An answer without the address (a draft, an old server) keeps the one the server gave before.
  const pinia = app.createPinia();
  app.setActivePinia(pinia);
  const store = app.useAppearanceStore();
  store.replace({ ...app.DEFAULT_APPEARANCE, sourceUrl: 'https://git.example.com/me/starry-api-fork' });
  const { sourceUrl: _omitted, ...withoutAddress } = app.DEFAULT_APPEARANCE;
  store.replace(withoutAddress);
  assert.equal(store.sourceUrl, 'https://git.example.com/me/starry-api-fork');
  store.preview({ ...app.DEFAULT_APPEARANCE, siteName: 'Draft' });
  assert.equal(store.sourceUrl, 'https://git.example.com/me/starry-api-fork');
});

test('the deployment agreement carries the disclaimer of both READMEs verbatim, and the docs index too', () => {
  const paragraphAfter = (text, heading) => text.slice(text.indexOf(heading) + heading.length).trim().split('\n')[0];
  const chinese = paragraphAfter(read('README.zh-CN.md'), '## 免责声明');
  const englishText = paragraphAfter(read('README.md'), '## Disclaimer');
  assert.match(chinese, /^Starry API 是独立的开源项目/);
  assert.match(englishText, /^Starry API is an independent open-source project\. It is not affiliated with, endorsed by or sponsored by/);
  assert.ok(read('docs/legal/DEPLOYMENT_AGREEMENT.md').includes(chinese), 'the Chinese agreement must carry the README disclaimer');
  assert.ok(read('docs/legal/DEPLOYMENT_AGREEMENT.en.md').includes(englishText), 'the English agreement must carry the README disclaimer');
  const index = read('docs/README.md');
  assert.ok(index.includes(chinese), 'docs/README.md must carry the Chinese disclaimer verbatim');
  assert.ok(index.includes(englishText), 'docs/README.md must carry the English disclaimer verbatim');
  // Both READMEs point to the agreements that put the responsibility on the deployer.
  for (const readme of ['README.md', 'README.zh-CN.md']) {
    assert.ok(read(readme).includes('docs/legal/DEPLOYMENT_AGREEMENT'), `${readme} must link the deployment agreement`);
    assert.ok(read(readme).includes('docs/legal/PLUGIN_AGREEMENT'), `${readme} must link the plugin agreement`);
  }
});

test('no page links to the licence, the source or the disclaimer, or shows a copyright line; the layout asks Root once instead', () => {
  const layout = readFileSync('src/layouts/DefaultLayout.vue', 'utf8');
  assert.ok(layout.includes('<LegalConsentDialog />'));
  assert.ok(!/all rights reserved/i.test(layout));
  const router = readFileSync('src/router/index.ts', 'utf8');
  const standalone = router.slice(0, router.indexOf("import('@/layouts/DefaultLayout.vue')"));
  const views = [...new Set([...standalone.matchAll(/import\('@\/(views\/[\w/]+\.vue)'\)/g)].map((match) => match[1]))];
  assert.deepEqual(views.sort(), [
    'views/auth/ChangePasswordView.vue',
    'views/auth/LoginView.vue',
    'views/auth/SmtpVerifyView.vue',
    'views/system/MaintenanceView.vue',
  ]);
  for (const file of ['layouts/DefaultLayout.vue', ...views]) {
    const text = readFileSync(`src/${file}`, 'utf8');
    for (const gone of ['SourceNotice', 'LICENSE_URL', 'THIRD_PARTY_NOTICES_HREF', 'disclaimerText']) {
      assert.ok(!text.includes(gone), `${file} must not show ${gone}`);
    }
    // LGPL-2.1, section 6: a running work that shows copyright notices must show logback's among them, with a reference
    // to its licence. Without the link to the notices, the console shows no copyright line at all.
    assert.ok(!/©|&copy;/.test(text), `${file} must not show a copyright line`);
  }
});

test('turning on plugins needs the plugin agreement read and accepted, here and on the server, and the guide points to it', () => {
  const page = readFileSync('src/views/settings/PluginSettingsView.vue', 'utf8');
  assert.match(page, /<DeveloperModeDialog\b/, 'the plugin page turns developer mode on through its dialog');
  assert.ok(!page.includes('pluginsApi.enable('), 'and in no other way');
  const view = readFileSync('src/views/settings/components/plugins/DeveloperModeDialog.vue', 'utf8');
  assert.ok(view.includes('kind="plugin"'), 'the developer-mode dialog shows the plugin agreement');
  assert.ok(view.includes('data-test="plugin-agreement-accept"'));
  assert.match(view, /:disabled="busy \|\| !agreement \|\| !agreementRead"/, 'the box opens once the agreement has been read');
  assert.match(view, /:disabled="\s*!form\.acceptRisk \|\|\s*!agreement \|\|/, '"verify and turn on" waits for the acceptance');
  assert.match(view, /agreementSha256: agreement\.value\.sha256/, 'the request quotes the text that was shown');
  const security = read('service/src/main/java/tech/starryapi/plugin/PluginSecurityService.java');
  assert.match(security, /if \(!request\.acceptRisk\(\)\) return Mono\.error\(error\(HttpStatus\.BAD_REQUEST,\s*"PLUGIN_RISK_ACCEPTANCE_REQUIRED"/);
  assert.ok(security.includes('"PLUGIN_AGREEMENT_CHANGED"'));
  assert.ok(security.includes('.note("agreement", agreed)'), 'the audit names the text that was accepted');
  const guide = read('docs/PLUGINS.md');
  assert.ok(guide.includes('](legal/PLUGIN_AGREEMENT.md)'), 'docs/PLUGINS.md must link the plugin agreement');
  for (const file of ['docs/legal/PLUGIN_AGREEMENT.md', 'docs/legal/PLUGIN_AGREEMENT.en.md']) {
    assert.match(read(file), /^<!-- starry-agreement: plugin \d+\.\d+ -->\n/);
  }
});

test('maintenance mode still serves the third-party notices the dialog links to', () => {
  const filter = read('service/src/main/java/tech/starryapi/admin/SystemMaintenanceWebFilter.java');
  assert.ok(filter.includes(`"/${THIRD_PARTY_NOTICES_FILE}"`), 'the maintenance filter must let the notices file through');
  assert.equal(app.THIRD_PARTY_NOTICES_HREF, `./${THIRD_PARTY_NOTICES_FILE}`);
});

test('the package metadata and the licence files name the same licence', () => {
  assert.equal(JSON.parse(readFileSync('package.json', 'utf8')).license, 'AGPL-3.0-only');
  assert.equal(JSON.parse(readFileSync('package-lock.json', 'utf8')).packages[''].license, 'AGPL-3.0-only');
  const says = (file, pattern) => assert.ok(pattern.test(read(file)), `${file} must match ${pattern}`);
  says('LICENSE', /GNU AFFERO GENERAL PUBLIC LICENSE\s+Version 3, 19 November 2007/);
  says('plugin-api/LICENSE', /Apache License\s+Version 2\.0, January 2004/);
  says('NOTICE', /SPDX-License-Identifier: AGPL-3\.0-only/);
  says('NOTICE', /Additional permission under section 7/);
  says('README.md', /Additional permission under section 7/);
});
