import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { createServer } from 'vite';

const server = await createServer({
  appType: 'custom',
  configFile: false,
  server: { middlewareMode: true, ws: false },
});
after(() => server.close());

const {
  exportContainerRawdata,
  exportTemplateRawdata,
  parseConfigSyncImport,
  parseStandaloneContainerImport,
  remapContainerId,
  remapCreateBodyContainerIds,
  templateToWire,
} = await server.ssrLoadModule('/src/utils/serviceConfigExport.ts');
const { FormI18nError } = await server.ssrLoadModule('/src/utils/formI18n.ts');

test('remapContainerId appends suffix and respects max length', () => {
  assert.equal(remapContainerId('c-agentserver', 'abcd1234'), 'c-agentserver-abcd1234');
  const long = `c-${'x'.repeat(120)}`;
  const out = remapContainerId(long, 'abcd1234');
  assert.ok(out.length <= 100);
  assert.ok(out.endsWith('-abcd1234'));
});

test('parseConfigSyncImport remaps fixed container ids so upsert will create new rows', () => {
  const bodies = parseConfigSyncImport({
    type: 'config_sync',
    rawdata: {
      containers: [
        {
          container_id: 'c-agentserver',
          name: 'agentserver',
          image: 'example/agentserver:dev',
          volumeMounts: [{ name: 'swarm-code', mountPath: '/app' }],
        },
        {
          container_id: 'c-jiuwenbox',
          name: 'jiuwenbox',
          image: 'example/box:dev',
        },
      ],
      templates: [
        {
          template_id: 'default',
          template_name: 'default',
          main_container_id: 'c-agentserver',
          sidecar_container_ids: ['c-jiuwenbox'],
          volumes: [{ name: 'swarm-code', hostPath: { path: '/code', type: 'Directory' } }],
        },
      ],
      scopes: [],
    },
  });

  assert.equal(bodies.length, 1);
  const [body] = bodies;
  assert.notEqual(body.main_container_id, 'c-agentserver');
  assert.match(body.main_container_id, /^c-agentserver-[0-9a-f]{12}$/);
  assert.equal(body.sidecar_container_ids?.length, 1);
  assert.match(body.sidecar_container_ids[0], /^c-jiuwenbox-[0-9a-f]{12}$/);

  const containers = body.data?.config_sync?.containers ?? [];
  assert.equal(containers.length, 2);
  const ids = containers.map((c) => c.container_id);
  assert.deepEqual(ids.sort(), [body.main_container_id, body.sidecar_container_ids[0]].sort());
  // 同一批导入共用短后缀
  assert.equal(
    body.main_container_id.slice(-8),
    body.sidecar_container_ids[0].slice(-8),
  );
  assert.equal(body.volumes?.length, 1);
});

test('multi-template import keeps shared containers and each template’s scopes', () => {
  const bodies = parseConfigSyncImport({
    containers: [{ container_id: 'shared', name: 'agent', image: 'agent:test' }],
    templates: ['one', 'two'].map((id) => ({
      template_id: id, template_name: id, main_container_id: 'shared',
    })),
    scopes: [{ template_id: 'one', scope_id: 'first' }, { template_id: 'two', scope_id: 'second' }],
  });
  assert.equal(bodies.length, 2);
  assert.equal(bodies[0].main_container_id, bodies[1].main_container_id);
  assert.deepEqual(bodies.map((body) => body.data.config_sync.scopes[0].scope_id), ['first', 'second']);
});

test('batch import rejects scopes which cannot be assigned to a template', () => {
  assert.throws(
    () => parseConfigSyncImport({
      containers: [],
      templates: [{ template_id: 'one' }, { template_id: 'two' }],
      scopes: [{ scope_id: 'unmatched', template_id: 'missing' }],
    }),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.importScopeTemplateMismatch',
  );
});

test('standalone container JSON round trip retains the spec and makes a fresh ID', () => {
  const template = {
    container_id: 'original', template_name: 'Original', name: 'agent', image: 'agent:test',
    enabled: false, command: ['python'], args: ['-V'], readiness_probe: { exec: { command: ['true'] } },
  };
  const payload = exportContainerRawdata(template);
  assert.deepEqual(payload.templates, []);
  const restored = parseStandaloneContainerImport(payload);
  assert.match(restored.container_id, /^original-[0-9a-f]{12}$/);
  for (const key of ['template_name', 'name', 'image', 'enabled', 'command', 'args', 'readiness_probe']) {
    assert.deepEqual(restored[key], template[key]);
  }
});

test('runtime export falls back to the inline spec and rejects missing bound containers', async () => {
  const row = {
    template_id: 'runtime', template_name: 'Runtime',
    main_container_id: 'main', sidecar_container_ids: ['sidecar'],
    data: { config_sync: { containers: [{ container_id: 'sidecar', image: 'sidecar:test' }] } },
  };
  const catalog = [{ container_id: 'main', name: 'runner', image: 'runner:test' }];
  const exported = await exportTemplateRawdata(row, catalog);
  assert.deepEqual(exported.containers.map((container) => container.container_id), ['main', 'sidecar']);
  await assert.rejects(
    exportTemplateRawdata(row, []),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.exportContainerMissing'
      && err.params.id === 'main',
  );
});

test('runtime export looks up bound container IDs and only falls back on HTTP 404', async (t) => {
  for (const [name, value] of Object.entries({
    document: { cookie: '', documentElement: { lang: '' } },
    localStorage: { getItem: () => null },
    window: { location: { origin: 'http://manager.test' } },
  })) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, { configurable: true, value });
    t.after(() => {
      if (previous) Object.defineProperty(globalThis, name, previous);
      else delete globalThis[name];
    });
  }

  const requestedIds = [];
  let sidecarStatus = 404;
  t.mock.method(globalThis, 'fetch', async (url) => {
    const path = new URL(url).pathname;
    assert.match(path, /^\/api\/v1\/container-templates\//);
    const id = path.split('/').pop();
    requestedIds.push(id);
    if (id === 'main-id') {
      return Response.json({
        code: 200,
        data: { container_id: id, template_id: id, name: 'runner', image: 'runner:test' },
      });
    }
    return Response.json({ detail: 'Gateway unavailable' }, { status: sidecarStatus });
  });

  const row = {
    template_id: 'runtime-id',
    template_name: 'Runtime',
    main_container_id: 'main-id',
    sidecar_container_ids: ['sidecar-id'],
    data: { config_sync: { containers: [{ container_id: 'sidecar-id', image: 'sidecar:test' }] } },
  };
  const exported = await exportTemplateRawdata(row);
  assert.deepEqual(requestedIds, ['main-id', 'sidecar-id']);
  assert.deepEqual(exported.containers.map((container) => container.image), ['runner:test', 'sidecar:test']);

  sidecarStatus = 503;
  await assert.rejects(exportTemplateRawdata(row), { status: 503, detail: 'Gateway unavailable' });
});

test('remapCreateBodyContainerIds is a no-op when no inline containers', () => {
  const body = {
    template_name: 'x',
    main_container_id: 'c-existing',
    data: { config_sync: { source_template_id: 'default' } },
  };
  assert.deepEqual(remapCreateBodyContainerIds(body), body);
});

test('initContainer marks round-trip: ordered subset remapped, out-of-bound dropped', () => {
  const { body, templateCount } = parseConfigSyncImport({
    type: 'config_sync',
    rawdata: {
      containers: [
        { container_id: 'c-agentserver', name: 'agentserver', image: 'example/agentserver:dev' },
        { container_id: 'c-helper', name: 'spire-helper', image: 'example/helper:dev',
          restartPolicy: 'Always',
          readinessProbe: { exec: { command: ['test', '-S', '/s.sock'] } } },
        { container_id: 'c-box', name: 'jiuwenbox', image: 'example/box:dev' },
      ],
      templates: [
        {
          template_id: 'default',
          template_name: 'default',
          main_container_id: 'c-agentserver',
          sidecar_container_ids: ['c-helper', 'c-box'],
          // 有序 init 子集：helper 先启动；越界引用应被丢弃
          init_sidecar_container_ids: ['c-helper', 'c-ghost'],
        },
      ],
      scopes: [],
    },
  });

  assert.equal(templateCount, 1);
  assert.deepEqual(body.sidecar_container_ids?.length, 2);
  // init 标记保序且同步重映射；越界的 c-ghost 被丢弃
  assert.equal(body.init_sidecar_container_ids?.length, 1);
  assert.match(body.init_sidecar_container_ids[0], /^c-helper-[0-9a-f]{12}$/);
  // 同一批导入共用短后缀（与 sidecar 重映射一致）
  assert.equal(body.init_sidecar_container_ids[0].slice(-8), body.sidecar_container_ids?.[0].slice(-8));
  // 容器 wire 的 restartPolicy / exec 探针随容器保留（后端 wire_to_row 落列）
  const helper = (body.data?.config_sync?.containers ?? []).find((c) => c.container_id === body.init_sidecar_container_ids[0]);
  assert.equal(helper?.restartPolicy, 'Always');
  assert.deepEqual(helper?.readinessProbe?.exec?.command, ['test', '-S', '/s.sock']);
});

test('templateToWire exports init marks only when configured (ordered)', () => {
  const base = {
    template_id: 't1', template_name: 't', pod_name: 'agentserver', namespace: '',
    sse_path: '/sse', scope_concurrency: 3, pod_concurrency: 2, session_ttl: 60,
    pod_ttl: 300, min_idle_pods: 0, ready_timeout: 300,
    main_container_id: 'm',
  };
  const wire = templateToWire({ ...base });
  assert.equal('init_sidecar_container_ids' in wire, false);
  const withInit = templateToWire({ ...base, sidecar_container_ids: ['a', 'b'], init_sidecar_container_ids: ['b'] });
  assert.deepEqual(withInit.init_sidecar_container_ids, ['b']);
  assert.deepEqual(withInit.sidecar_container_ids, ['a', 'b']);
});

test('parseConfigSyncImport rejects invalid structure with FormI18nError keys', () => {
  assert.throws(
    () => parseConfigSyncImport([]),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.importRootMustBeObject',
  );
  assert.throws(
    () => parseConfigSyncImport({ rawdata: [] }),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.importRawdataMustBeObject',
  );
  assert.throws(
    () => parseConfigSyncImport({ foo: 1 }),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.importUnsupportedJson',
  );
  assert.throws(
    () => parseConfigSyncImport({ templates: [], containers: [] }),
    (err) => err instanceof FormI18nError && err.key === 'serviceConfigTemplate.importTemplatesEmpty',
  );
});
