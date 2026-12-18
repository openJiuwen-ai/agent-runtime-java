import assert from 'node:assert/strict';
import test from 'node:test';
import React from 'react';
import { act, create } from 'react-test-renderer';
import { createServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const globals = ['window', 'document', 'localStorage', 'fetch', 'setTimeout', 'clearTimeout'];
const originals = new Map(globals.map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));
const originalNow = Date.now;
const nativeSetTimeout = globalThis.setTimeout;
const nativeClearTimeout = globalThis.clearTimeout;
globalThis.window = { location: { origin: 'http://localhost', protocol: 'http:' } };
globalThis.document = { cookie: '', documentElement: { lang: '' }, addEventListener() {}, removeEventListener() {} };
globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
const cacheDir = await mkdtemp(join(tmpdir(), 'wizard-deployment-status-'));
const server = await createServer({
  cacheDir, optimizeDeps: { noDiscovery: true, include: [] }, configFile: false,
  ssr: { noExternal: ['react-router-dom', 'react-router'], resolve: { conditions: ['module', 'import'] } },
  resolve: { alias: [
    { find: /^react-router-dom$/, replacement: join(process.cwd(), 'node_modules/react-router-dom/dist/index.mjs') },
    { find: /^react-router$/, replacement: join(process.cwd(), 'node_modules/react-router/dist/development/index.mjs') },
  ] },
  esbuild: { jsx: 'automatic' }, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom',
});
const reply = (data, status = 200) => new Response(JSON.stringify(status === 200 ? { code: 200, data } : { detail: data }), { status });
const initialTask = { deployment_id: 'task-one', namespace: 'team-a', cluster_name: 'Test cluster', status: 'pending', action: 'up', instance_jid: null, progress: { phases: {}, components: {} }, params: {} };
const initialInstance = { cluster_id: 'cluster-one', gateway_status: 'online', runtime_status: 'online', data: { deploy_source: 'manager-deploy', deployment_id: 'task-one' } };
let task, instance, taskError, probeError, saveError, beforeSave, requests, now, timers, timerId;

try {
  const { MemoryRouter } = await server.ssrLoadModule('react-router-dom');
  const { WizardDeploymentStatus } = await server.ssrLoadModule('/src/pages/wizard/WizardDeploymentStatus.tsx');
  // Load the real translations so every assertion uses the user-visible label.
  const { default: i18n } = await server.ssrLoadModule('/src/i18n/index.ts');
  await i18n.changeLanguage('en');

  function reset(patch = {}) {
    task = { ...initialTask, ...patch };
    instance = { ...initialInstance };
    taskError = probeError = saveError = '';
    beforeSave = null;
    requests = [];
    now = 0;
    timers = new Map(); timerId = 0;
    Date.now = () => now;
    globalThis.setTimeout = (callback, delay, ...args) => {
      if (delay !== 3000) return nativeSetTimeout(callback, delay, ...args);
      const id = { testTimer: ++timerId };
      timers.set(id, callback);
      return id;
    };
    globalThis.clearTimeout = id => timers.delete(id) || nativeClearTimeout(id);
    globalThis.fetch = async (url, options = {}) => {
      const path = new URL(url).pathname;
      requests.push([options.method || 'GET', path]);
      if (path.endsWith('/deployments/task-one')) return taskError ? reply(taskError, 503) : reply(task);
      if (path.endsWith('/instances/health-probe')) return probeError ? reply(probeError, 503) : reply({ probed: 2, alive: 2, dead: 0, skipped: 0 });
      if (path.endsWith('/instances/cluster-one')) {
        if (options.method === 'PATCH') {
          if (beforeSave) await beforeSave;
          if (saveError) return reply(saveError, 503);
          instance = { ...instance, ...JSON.parse(options.body) };
        }
        return reply(instance);
      }
      throw new Error('Unexpected request: ' + path);
    };
  }
  const label = node => node.children.map(child => typeof child === 'string' ? child : label(child)).join('');
  const findButton = (renderer, text) => renderer.root.findAllByType('button').find(node => label(node).includes(text));
  const continueButton = renderer => findButton(renderer, 'Continue with cluster admission');
  const pageText = renderer => label(renderer.root);
  async function mount(t) {
    const continued = [], left = [];
    let renderer;
    await act(async () => { renderer = create(React.createElement(MemoryRouter, null, React.createElement(WizardDeploymentStatus, { deploymentId: 'task-one', onContinue: id => continued.push(id), onLeave: () => left.push(true) }))); });
    t.after(async () => { await act(async () => renderer.unmount()); });
    return { renderer, continued, left };
  }
  async function tick(advance = 3000) {
    now += advance;
    const pending = [...timers.entries()];
    timers.clear();
    await act(async () => { for (const [, callback] of pending) callback(); });
  }

  await test('pending and running tasks stay in the wizard with automatic phase progress', async t => {
    reset();
    const { renderer, left } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /waiting to run/);
    task = { ...task, status: 'running', progress: { phases: { validate: 'ok', render: 'start' }, components: {} } };
    await tick();
    assert.match(pageText(renderer), /Services are being deployed/);
    assert.match(pageText(renderer), /In progress/);
    const link = renderer.root.findByType('a');
    assert.equal(link.props.href, '/manager/deployments/task-one');
    assert.equal(link.props.target, '_blank');
    await act(async () => findButton(renderer, 'Leave for now').props.onClick());
    assert.deepEqual(left, [true]);
  });

  await test('task success waits for registration and both live service statuses', async t => {
    reset({ status: 'success' });
    const { renderer, continued } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /automatic cluster registration/);
    task = { ...task, instance_jid: 'cluster-one' };
    instance.runtime_status = 'offline';
    await tick();
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /Waiting for Gateway and Runtime/);
    instance.runtime_status = 'online';
    await tick();
    assert.equal(continueButton(renderer).props.disabled, false);
    await act(async () => continueButton(renderer).props.onClick());
    assert.deepEqual(continued, ['cluster-one']);
    instance.gateway_status = 'offline';
    await tick();
    assert.equal(continueButton(renderer).props.disabled, true, 'later health loss must invalidate readiness');
  });

  await test('registration timeout remains recoverable by refreshing in place', async t => {
    reset({ status: 'success' });
    const { renderer } = await mount(t);
    await tick(60_000);
    assert.equal(timers.size, 0);
    assert.match(pageText(renderer), /registration is not confirmed/);
    assert.equal(continueButton(renderer).props.disabled, true);
    task = { ...task, instance_jid: 'cluster-one' };
    await act(async () => findButton(renderer, 'Refresh').props.onClick());
    assert.equal(continueButton(renderer).props.disabled, false);
  });

  await test('failure and auto-registration failure never unlock admission', async t => {
    reset({ status: 'failed', error_summary: 'apply failed' });
    const { renderer } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /apply failed/);
    assert.equal(timers.size, 0);
    task = { ...task, status: 'success', error_summary: null, progress: { ...task.progress, auto_register: 'registration failed' } };
    await act(async () => findButton(renderer, 'Refresh').props.onClick());
    assert.match(pageText(renderer), /could not be registered automatically/);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.equal(timers.size, 0);
  });

  await test('a failed status refresh invalidates a previously ready cluster', async t => {
    reset({ status: 'success', instance_jid: 'cluster-one' });
    const { renderer } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, false);
    taskError = 'task unavailable';
    await tick();
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /task unavailable/);
    taskError = '';
    await tick();
    assert.equal(continueButton(renderer).props.disabled, false);
  });

  await test('failed explicit connection probes block stale readiness until a successful retry', async t => {
    reset({ status: 'success', instance_jid: 'cluster-one' });
    const { renderer } = await mount(t);
    probeError = 'probe unavailable';
    await act(async () => findButton(renderer, 'Check connections again').props.onClick());
    assert.match(pageText(renderer), /probe unavailable/);
    assert.equal(continueButton(renderer).props.disabled, true);
    probeError = '';
    await act(async () => findButton(renderer, 'Check connections again').props.onClick());
    assert.equal(continueButton(renderer).props.disabled, false);
    assert.equal(requests.filter(([method, path]) => method === 'POST' && path.endsWith('/health-probe')).length, 2);
  });

  await test('admission opens only after saving connection confirmation once', async t => {
    reset({ status: 'success', instance_jid: 'cluster-one' });
    const { renderer, continued } = await mount(t);
    let finishSave;
    beforeSave = new Promise(resolve => { finishSave = resolve; });
    const click = continueButton(renderer).props.onClick;
    await act(async () => { click(); click(); });
    assert.equal(findButton(renderer, 'Saving connection confirmation').props.disabled, true);
    assert.deepEqual(continued, []);
    assert.equal(requests.filter(([method]) => method === 'PATCH').length, 1);
    await act(async () => finishSave());
    assert.deepEqual(continued, ['cluster-one']);
    assert.deepEqual(instance.data, { deploy_source: 'manager-deploy', deployment_id: 'task-one', manager_setup: { method: 'deploy', connection_verified: true } });
  });

  await test('a failed confirmation keeps the deployment status open and permits retry', async t => {
    reset({ status: 'success', instance_jid: 'cluster-one' });
    const { renderer, continued } = await mount(t);
    saveError = 'instance update unavailable';
    await act(async () => continueButton(renderer).props.onClick());
    assert.deepEqual(continued, []);
    assert.match(pageText(renderer), /instance update unavailable/);
    assert.equal(continueButton(renderer).props.disabled, false);
    saveError = '';
    await act(async () => continueButton(renderer).props.onClick());
    assert.deepEqual(continued, ['cluster-one']);
  });

  await test('continuing rechecks connectivity before recording confirmation', async t => {
    reset({ status: 'success', instance_jid: 'cluster-one' });
    const { renderer, continued } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, false);
    instance.runtime_status = 'offline';
    await act(async () => continueButton(renderer).props.onClick());
    assert.deepEqual(continued, []);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.equal(requests.filter(([method]) => method === 'PATCH').length, 0);
  });

  await test('a completed removal task never advances to cluster setup', async t => {
    reset({ status: 'success', action: 'down', instance_jid: 'cluster-one' });
    const { renderer } = await mount(t);
    assert.equal(continueButton(renderer).props.disabled, true);
    assert.match(pageText(renderer), /finished removing services/);
    assert.equal(requests.some(([, path]) => path.endsWith('/instances/cluster-one')), false);
  });
} finally {
  await server.close();
  await rm(cacheDir, { recursive: true, force: true });
  Date.now = originalNow;
  for (const [key, descriptor] of originals) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
}
