import assert from 'node:assert/strict';
import test from 'node:test';
import { createServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const cacheDir = await mkdtemp(join(tmpdir(), 'cluster-progress-test-'));
const server = await createServer({ cacheDir, optimizeDeps: { noDiscovery: true, include: [] }, configFile: false, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
try {
  const { activeAdmissionRules, deriveClusterSetupProgress, isActiveConfiguration, verifyClusterSetupProgress, completedClusterSetupStages } = await server.ssrLoadModule('/src/utils/clusterSetupProgress.ts');
  const now = Date.parse('2026-11-02T12:00:00Z');
  const instance = { cluster_id: 'one', gateway_status: 'pending', runtime_status: 'pending' };
  const allow = { enabled: true, expires_at: null, subject_type: 'user', subject_id: 'user-one', login_policy: 'allow' };
  const binding = { enabled: true, expires_at: null };
  const input = { instance, users: [], orgs: [], agents: [], runtimes: [] };

  test('re-entry selects the first missing saved configuration in dependency order', () => {
    assert.equal(deriveClusterSetupProgress(input, now).nextSection, 'access');
    const admitted = { ...input, users: [allow] };
    assert.equal(deriveClusterSetupProgress(admitted, now).nextSection, 'agent-resources');
    const agentsOnly = { ...admitted, agents: [binding] };
    assert.equal(deriveClusterSetupProgress(agentsOnly, now).nextSection, 'service-resources');
    const complete = deriveClusterSetupProgress({ ...agentsOnly, runtimes: [binding] }, now);
    assert.equal(complete.nextSection, 'status');
    assert.equal(complete.completedConfigurations, 3);
    assert.equal(complete.configurationComplete, true);
    assert.equal(complete.connected, false, 'saved offline configuration must not imply live connectivity');
  });

  test('denied, expired or disabled rules cannot complete admission', () => {
    assert.equal(activeAdmissionRules([{ ...allow, enabled: false }], now).length, 0);
    assert.equal(activeAdmissionRules([{ ...allow, login_policy: 'deny' }], now).length, 0);
    assert.equal(activeAdmissionRules([{ ...allow, expires_at: '2026-11-02T12:00:00Z' }], now).length, 0);
    assert.equal(activeAdmissionRules([allow, { ...allow, login_policy: 'deny' }], now).length, 0);
    assert.equal(activeAdmissionRules([allow, { ...allow, login_policy: 'deny', enabled: false }], now).length, 1);
    const progress = deriveClusterSetupProgress({ ...input, orgs: [{ ...allow, subject_type: 'org' }] }, now);
    assert.equal(progress.admission.total, 1);
    assert.equal(progress.nextSection, 'agent-resources');
  });

  test('resource expiry checks UTC timestamps and ignore disabled bindings', () => {
    assert.equal(isActiveConfiguration({ ...binding, expires_at: '2026-11-02T12:00:00' }, now), false);
    assert.equal(isActiveConfiguration({ ...binding, expires_at: '2026-11-02T13:00:00' }, now), true);
    assert.equal(isActiveConfiguration({ ...binding, expires_at: 'invalid' }, now), false);
    const progress = deriveClusterSetupProgress({ ...input, users: [allow], agents: [binding], runtimes: [{ ...binding, enabled: false }] }, now);
    assert.equal(progress.nextSection, 'service-resources');
    assert.equal(progress.configurationComplete, false);
    const waitingAgents = deriveClusterSetupProgress({ ...input, users: [allow], runtimes: [binding] }, now);
    assert.equal(waitingAgents.nextSection, 'agent-resources');
  });

  const savedInstance = { ...instance, cluster_name: 'Saved cluster', namespace: 'team-a', gateway_host: 'http://gateway:19000', runtime_host: 'http://runtime:8091', gateway_status: 'online', runtime_status: 'online' };
  const configured = {
    instance: savedInstance, users: [allow], orgs: [],
    agents: [{ ...binding, ref_template_id: 'agent' }], runtimes: [{ ...binding, ref_template_id: 'runtime' }],
    agentTemplates: [{ template_id: 'agent', enabled: true }], runtimeTemplates: [{ template_id: 'runtime', enabled: true }],
  };

  test('an online cluster stays incomplete until admission, agent and runtime resources are saved', () => {
    for (const patch of [{ users: [] }, { runtimes: [] }, { agents: [] }]) {
      const progress = verifyClusterSetupProgress({ ...configured, ...patch }, now);
      assert.equal(progress.connected, true);
      assert.equal(progress.configurationComplete, false);
      assert.equal(completedClusterSetupStages(progress)[5], false);
    }
    const complete = verifyClusterSetupProgress(configured, now);
    assert.deepEqual(completedClusterSetupStages(complete), { 1: true, 2: true, 3: true, 4: true, 5: true });
  });

  test('completion checks reject disabled templates and expired resources', () => {
    for (const patch of [
      { agentTemplates: [{ template_id: 'agent', enabled: false }] },
      { runtimeTemplates: [{ template_id: 'runtime', enabled: false }] },
      { agents: [{ ...configured.agents[0], expires_at: '2026-11-02T11:00:00Z' }] },
      { runtimes: [{ ...configured.runtimes[0], enabled: false }] },
    ]) {
      const progress = verifyClusterSetupProgress({ ...configured, ...patch }, now);
      assert.equal(progress.configurationComplete, false);
      assert.equal(completedClusterSetupStages(progress)[5], false);
    }
  });

  test('sidebar completion is independent of visited steps and requires saved connection settings', () => {
    const progress = verifyClusterSetupProgress({ ...configured, users: [] }, now);
    assert.deepEqual(completedClusterSetupStages(progress), { 1: true, 2: false, 3: true, 4: true, 5: false });
    for (const patch of [{ namespace: '' }, { namespace: 'invalid namespace' }, { gateway_host: '' }, { runtime_host: 'ftp://runtime' }]) {
      const flags = completedClusterSetupStages(verifyClusterSetupProgress({ ...configured, instance: { ...savedInstance, ...patch } }, now));
      assert.equal(flags[1], false);
      assert.equal(flags[5], false);
    }
    const disconnected = completedClusterSetupStages(verifyClusterSetupProgress({ ...configured, instance: { ...savedInstance, runtime_status: 'offline' } }, now));
    assert.deepEqual(disconnected, { 1: true, 2: true, 3: true, 4: true, 5: false });
  });
} finally {
  await server.close();
  await rm(cacheDir, { recursive: true, force: true });
}
