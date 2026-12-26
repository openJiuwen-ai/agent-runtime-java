import assert from 'node:assert/strict';
import test from 'node:test';
import React from 'react';
import { act, create } from 'react-test-renderer';
import { createServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const globals = ['window', 'document', 'localStorage', 'fetch', 'setTimeout'];
const originals = new Map(globals.map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));
const nativeSetTimeout = globalThis.setTimeout;
const nativeClearTimeout = globalThis.clearTimeout;
globalThis.window = { location: { origin: 'http://localhost', protocol: 'http:' } };
globalThis.document = { cookie: '', documentElement: { lang: '' }, addEventListener() {}, removeEventListener() {} };
globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };
globalThis.setTimeout = (callback, delay, ...args) => {
  if (typeof delay === 'number' && delay >= 4000) {
    const id = nativeSetTimeout(() => {}, 0);
    nativeClearTimeout(id);
    return id;
  }
  return nativeSetTimeout(callback, delay, ...args);
};
const cacheDir = await mkdtemp(join(tmpdir(), 'other-config-tab-'));
const server = await createServer({
  cacheDir, optimizeDeps: { noDiscovery: true, include: [] }, configFile: false,
  esbuild: { jsx: 'automatic' }, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom',
});

const reply = (data, status = 200) => new Response(
  JSON.stringify(status === 200 ? { code: 200, data } : { detail: data }),
  { status, headers: { 'Content-Type': 'application/json' } },
);

try {
  const { OtherConfigTab } = await server.ssrLoadModule(
    '/src/pages/instance/instanceConfigPanel/OtherConfigTab.tsx',
  );
  const { default: i18n } = await server.ssrLoadModule('/src/i18n/index.ts');
  const { useUiStore } = await server.ssrLoadModule('/src/stores/uiStore.ts');
  await i18n.changeLanguage('zh');

  const label = node => node.children.map(child => typeof child === 'string' ? child : label(child)).join('');
  const buttons = renderer => renderer.root.findAllByType('button');
  const saveButton = renderer => buttons(renderer).find(node => label(node).includes('保存'));
  const selects = renderer => renderer.root.findAllByType('select');
  const messages = () => useUiStore.getState().toasts.map(item => item.message);

  async function settle() {
    for (let i = 0; i < 4; i += 1) {
      await act(async () => {
        await new Promise(resolve => nativeSetTimeout(resolve, 0));
      });
    }
  }

  function installFetch(handler) {
    const requests = [];
    globalThis.fetch = async (url, options = {}) => {
      const path = new URL(url).pathname;
      const method = options.method || 'GET';
      const body = options.body ? JSON.parse(options.body) : undefined;
      const request = { method, path, body };
      requests.push(request);
      return handler(request);
    };
    return requests;
  }

  async function mount(t, handler) {
    const requests = installFetch(handler);
    useUiStore.setState({ toasts: [], leavingIds: new Set() });
    let renderer;
    await act(async () => {
      renderer = create(React.createElement(OtherConfigTab, { instanceId: 'one' }));
    });
    await settle();
    t.after(async () => {
      await act(async () => renderer.unmount());
    });
    return { renderer, requests };
  }

  function loadedResponse(request) {
    if (request.path.endsWith('/user-preference-default')) {
      return reply({ preferred_language: 'zh', updated_at: '2026-12-17T01:00:00Z' });
    }
    if (request.path.endsWith('/model-response-language-default')) {
      return reply({ model_response_language: 'auto', updated_at: '2026-12-17T02:00:00Z' });
    }
    throw new Error(`Unexpected request: ${request.method} ${request.path}`);
  }

  await test('页面只有一个保存按钮，加载后可点，不发请求', async t => {
    const { renderer, requests } = await mount(t, loadedResponse);
    const saves = buttons(renderer).filter(node => label(node).includes('保存'));
    assert.equal(saves.length, 1);
    assert.equal(saves[0].props.disabled, false);
    assert.equal(selects(renderer).length, 2);
    assert.equal(requests.filter(item => item.method === 'PUT').length, 0);
  });

  await test('没有镜像时可直接保存当前显示的默认值', async t => {
    const { renderer, requests } = await mount(t, request => {
      if (request.method === 'GET') return reply('not found', 404);
      if (request.path.endsWith('/user-preference-default')) {
        return reply({ preferred_language: 'zh', updated_at: '2026-12-17T03:00:00Z' });
      }
      return reply({ model_response_language: 'auto', updated_at: '2026-12-17T04:00:00Z' });
    });
    assert.equal(selects(renderer)[0].props.value, 'zh');
    assert.equal(selects(renderer)[1].props.value, 'auto');
    assert.equal(saveButton(renderer).props.disabled, false);
    await act(async () => {
      saveButton(renderer).props.onClick();
    });
    await settle();
    assert.deepEqual(
      requests.filter(item => item.method === 'PUT').map(item => [item.path, item.body]),
      [
        ['/api/v1/instances/one/user-preference-default', { preferred_language: 'zh' }],
        ['/api/v1/instances/one/model-response-language-default', { model_response_language: 'auto' }],
      ],
    );
    assert.deepEqual(messages(), ['保存成功']);
  });

  await test('模型回复语言未读取完成前不渲染可保存的表单，返回已保存值后才出现', async t => {
    let release;
    const hold = new Promise(resolve => { release = resolve; });
    const { renderer, requests } = await mount(t, request => {
      if (request.path.endsWith('/model-response-language-default')) {
        return hold.then(() => reply({ model_response_language: 'zh', updated_at: '2026-12-17T02:00:00Z' }));
      }
      return loadedResponse(request);
    });
    assert.equal(selects(renderer).length, 0);
    assert.equal(saveButton(renderer), undefined);
    release();
    await settle();
    assert.equal(selects(renderer).length, 2);
    assert.equal(selects(renderer)[1].props.value, 'zh');
    assert.equal(saveButton(renderer).props.disabled, false);
    assert.equal(requests.filter(item => item.method === 'PUT').length, 0);
  });

  await test('一次保存同时提交两项，成功后只提示一次', async t => {
    let release;
    const hold = new Promise(resolve => { release = resolve; });
    let puts = 0;
    const { renderer, requests } = await mount(t, request => {
      if (request.method === 'GET') return loadedResponse(request);
      puts += 1;
      return hold.then(() => {
        if (request.path.endsWith('/user-preference-default')) {
          return reply({ preferred_language: 'en', updated_at: '2026-12-17T03:00:00Z' });
        }
        return reply({ model_response_language: 'zh', updated_at: '2026-12-17T04:00:00Z' });
      });
    });
    const [language, model] = selects(renderer);
    await act(async () => {
      language.props.onChange({ target: { value: 'en' } });
      model.props.onChange({ target: { value: 'zh' } });
    });
    assert.equal(saveButton(renderer).props.disabled, false);
    await act(async () => {
      saveButton(renderer).props.onClick();
    });
    assert.equal(puts, 2);
    release();
    await settle();
    const putBodies = requests.filter(item => item.method === 'PUT');
    assert.deepEqual(putBodies.map(item => item.body), [
      { preferred_language: 'en' },
      { model_response_language: 'zh' },
    ]);
    assert.deepEqual(messages(), ['保存成功']);
    assert.equal(saveButton(renderer).props.disabled, false);
  });

  await test('一项失败时保留选择并只提示失败项，重试再次提交两项', async t => {
    let modelFails = true;
    const { renderer, requests } = await mount(t, request => {
      if (request.method === 'GET') return loadedResponse(request);
      if (request.path.endsWith('/model-response-language-default')) {
        if (modelFails) return reply('gateway down', 500);
        return reply({ model_response_language: 'zh', updated_at: '2026-12-17T04:00:00Z' });
      }
      return reply({ preferred_language: 'en', updated_at: '2026-12-17T03:00:00Z' });
    });
    const [language, model] = selects(renderer);
    await act(async () => {
      language.props.onChange({ target: { value: 'en' } });
      model.props.onChange({ target: { value: 'zh' } });
    });
    await act(async () => {
      saveButton(renderer).props.onClick();
    });
    await settle();
    assert.deepEqual(messages(), ['模型回复语言默认值保存失败：gateway down']);
    assert.equal(selects(renderer)[1].props.value, 'zh');
    assert.equal(saveButton(renderer).props.disabled, false);
    const putsBeforeRetry = requests.filter(item => item.method === 'PUT').length;
    modelFails = false;
    useUiStore.setState({ toasts: [], leavingIds: new Set() });
    await act(async () => {
      saveButton(renderer).props.onClick();
    });
    await settle();
    const retryPuts = requests.filter(item => item.method === 'PUT').slice(putsBeforeRetry);
    assert.deepEqual(retryPuts.map(item => item.body), [
      { preferred_language: 'en' },
      { model_response_language: 'zh' },
    ]);
    assert.deepEqual(messages(), ['保存成功']);
  });

  await test('模型回复语言读取失败时保存跳过该项', async t => {
    const { renderer, requests } = await mount(t, request => {
      if (request.path.endsWith('/user-preference-default') && request.method === 'GET') {
        return reply({ preferred_language: 'zh', updated_at: '2026-12-17T01:00:00Z' });
      }
      if (request.path.endsWith('/model-response-language-default') && request.method === 'GET') {
        return reply('model read failed', 500);
      }
      if (request.method === 'PUT' && request.path.endsWith('/user-preference-default')) {
        return reply({ preferred_language: 'en', updated_at: '2026-12-17T03:00:00Z' });
      }
      throw new Error(`Unexpected request: ${request.method} ${request.path}`);
    });
    assert.equal(renderer.root.findAllByType('p').some(node => label(node) === 'model read failed'), true);
    assert.equal(selects(renderer).length, 1);
    await act(async () => {
      selects(renderer)[0].props.onChange({ target: { value: 'en' } });
    });
    assert.equal(saveButton(renderer).props.disabled, false);
    await act(async () => {
      saveButton(renderer).props.onClick();
    });
    await settle();
    assert.deepEqual(
      requests.filter(item => item.method === 'PUT').map(item => [item.path, item.body]),
      [['/api/v1/instances/one/user-preference-default', { preferred_language: 'en' }]],
    );
    assert.deepEqual(messages(), ['保存成功']);
  });
} finally {
  await server.close();
  await rm(cacheDir, { recursive: true, force: true });
  for (const [key, descriptor] of originals) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
}
