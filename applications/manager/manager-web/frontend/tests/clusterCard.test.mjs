import assert from 'node:assert/strict';
import test from 'node:test';
import React from 'react';
import { act, create } from 'react-test-renderer';
import { createServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const globals = ['window', 'document', 'localStorage', 'fetch'];
const originals = new Map(globals.map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));
globalThis.window = { location: { origin: 'http://localhost', protocol: 'http:' } };
globalThis.document = { cookie: '', documentElement: { lang: '' }, addEventListener() {}, removeEventListener() {} };
globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
const cacheDir = await mkdtemp(join(tmpdir(), 'cluster-card-test-'));
const server = await createServer({
  cacheDir, optimizeDeps: { noDiscovery: true, include: [] }, configFile: false,
  ssr: { noExternal: ['react-router-dom', 'react-router'], resolve: { conditions: ['module', 'import'] } },
  resolve: { alias: [
    { find: /^react-router-dom$/, replacement: join(process.cwd(), 'node_modules/react-router-dom/dist/index.mjs') },
    { find: /^react-router$/, replacement: join(process.cwd(), 'node_modules/react-router/dist/development/index.mjs') },
  ] },
  esbuild: { jsx: 'automatic' }, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom',
});
const reply = data => new Response(JSON.stringify({ code: 200, data }), { status: 200 });
const page = items => ({ items, total: items.length, page_size: 100 });
const binding = { enabled: true, expires_at: null };
const instance = { cluster_id: 'one', cluster_name: 'Saved cluster', namespace: 'team-a', gateway_host: 'http://gateway:19000', runtime_host: 'http://runtime:8091', gateway_status: 'online', runtime_status: 'online' };
const resources = { agents: [{ ...binding, ref_template_id: 'agent' }], runtimes: [{ ...binding, ref_template_id: 'runtime' }], users: [{ ...binding, subject_type: 'user', subject_id: 'user', login_policy: 'allow' }] };
const data = { agentTemplates: [{ template_id: 'agent', enabled: true }], runtimeTemplates: [{ template_id: 'runtime', enabled: true }] };

try {
  const { MemoryRouter } = await server.ssrLoadModule('react-router-dom');
  const { ClusterCard } = await server.ssrLoadModule('/src/pages/instance/ClusterCard.tsx');
  function mockApi(changes = {}) {
    const items = { ...resources, ...changes };
    globalThis.fetch = async url => {
      const path = new URL(url).pathname;
      if (path.endsWith('/users')) return reply({ items: items.users });
      if (path.endsWith('/orgs')) return reply({ items: [] });
      if (path.endsWith('/agent-resources')) return reply(page(items.agents));
      if (path.endsWith('/service-resources')) return reply(page(items.runtimes));
      throw new Error('Unexpected request: ' + path);
    };
  }
  const healthyBadge = renderer => renderer.root.findAll(node => node.type === 'span' && node.props.className === 'pill sm ok');
  async function mount(t, overrides = {}) {
    const props = { instance, catalog: { data, loading: false, error: null, reload: async () => {} }, revision: 'one', onChanged() {}, ...overrides };
    let renderer;
    await act(async () => { renderer = create(React.createElement(MemoryRouter, null, React.createElement(ClusterCard, props))); });
    t.after(async () => { await act(async () => renderer.unmount()); });
    return { renderer, props };
  }

  await test('online components cannot show Healthy before all required configuration is saved', async t => {
    for (const patch of [{ users: [] }, { runtimes: [] }, { agents: [] }]) {
      mockApi(patch);
      const { renderer } = await mount(t);
      assert.equal(healthyBadge(renderer).length, 0);
    }
    mockApi();
    const { renderer } = await mount(t);
    assert.equal(healthyBadge(renderer).length, 1);
  });

  await test('catalog loading and failed checks never show a stale Healthy badge', async t => {
    mockApi();
    for (const catalog of [{ data, loading: true, error: null }, { data, loading: false, error: 'failed' }]) {
      const { renderer } = await mount(t, { catalog: { ...catalog, reload: async () => {} } });
      assert.equal(healthyBadge(renderer).length, 0);
    }
    const { renderer, props } = await mount(t);
    assert.equal(healthyBadge(renderer).length, 1);
    await act(async () => renderer.update(React.createElement(MemoryRouter, null, React.createElement(ClusterCard, { ...props, instance: { ...instance, runtime_status: 'offline' } }))));
    assert.equal(healthyBadge(renderer).length, 0);
  });
} finally {
  await server.close();
  await rm(cacheDir, { recursive: true, force: true });
  for (const [key, descriptor] of originals) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
}
