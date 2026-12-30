import assert from 'node:assert/strict';
import { test } from 'node:test';
import path from 'node:path';
import { build } from 'esbuild';
import { JSDOM } from 'jsdom';

const dom = new JSDOM('<!DOCTYPE html><html><body></body></html>', { url: 'https://test.example' });
globalThis.window = dom.window;
for (const name of ['document', 'localStorage', 'sessionStorage', 'location', 'history']) globalThis[name] = dom.window[name];
Object.defineProperty(globalThis, 'navigator', { value: dom.window.navigator, configurable: true });

// 真的路由表和守卫；页面、登录状态和系统接口是替身。backend 是测试里那台服务。
const backend = { calls: [], down: false };
globalThis.backend = backend;
const stubs = {
  '@/stores/auth': `
    const state = { root: false };
    export const useAuthStore = () => ({
      isAuthenticated: true, isAdmin: true, requirePasswordChange: false, defaultRouteName: 'dashboard',
      get isRoot() { return state.root; },
      async loadPermissions(force) {
        backend.calls.push(force ? 'permissions' : 'permissions if unknown');
        if (backend.down) { state.root = false; throw new Error('502'); }
        state.root = true;
      },
    });`,
  '@/stores/ranking': `export const useRankingStore = () => ({ loaded: true, enabled: true });`,
  '@/api': `
    export const systemApi = { status: async () => {
      backend.calls.push('status');
      if (backend.down) throw new Error('502');
      return { maintenance: false };
    } };`,
  '@/utils/http': `export class ApiError extends Error {}`,
};
const compiled = await build({
  entryPoints: ['src/router/index.ts'],
  bundle: true,
  write: false,
  format: 'esm',
  platform: 'node',
  define: { 'process.env.NODE_ENV': '"production"' },
  alias: { '@': path.resolve('src') },
  plugins: [
    {
      name: 'stand-ins',
      setup(bundler) {
        bundler.onResolve({ filter: /\.vue$/ }, () => ({ path: 'page', namespace: 'stub' }));
        bundler.onResolve({ filter: /^@\// }, (args) =>
          Object.hasOwn(stubs, args.path) ? { path: args.path, namespace: 'stub' } : undefined,
        );
        bundler.onLoad({ filter: /.*/, namespace: 'stub' }, (args) => ({
          contents: stubs[args.path] ?? 'export default { render: () => null };',
        }));
      },
    },
  ],
});
const { default: router } = await import(
  `data:text/javascript;base64,${Buffer.from(compiled.outputFiles[0].text).toString('base64')}`
);

test('a tab or a filter in the address does not ask the backend who somebody is again', async () => {
  await router.push('/settings/plugins');
  assert.equal(router.currentRoute.value.name, 'settings-plugins');
  assert.deepEqual(backend.calls, ['status', 'permissions'], 'entering a page for Root asks');

  backend.calls.length = 0;
  backend.down = true;
  await router.push('/settings/plugins?tab=audit');
  await router.replace('/settings/plugins?tab=audit&outcome=DENIED');
  assert.equal(router.currentRoute.value.fullPath, '/settings/plugins?tab=audit&outcome=DENIED');
  assert.deepEqual(backend.calls, []);
});

test('entering a page for Root while the permissions can not be read does not open it', async () => {
  backend.down = false;
  await router.push('/dashboard');
  backend.down = true;
  await router.push('/settings/plugins?tab=audit');
  assert.equal(router.currentRoute.value.name, 'dashboard');
});
