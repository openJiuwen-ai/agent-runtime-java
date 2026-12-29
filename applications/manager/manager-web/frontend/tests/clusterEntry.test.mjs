import assert from 'node:assert/strict';
import test from 'node:test';
import { createServer } from 'vite';

const server = await createServer({ configFile: false, server: { middlewareMode: true } });
const { clusterEntryState, clusterDeploymentWizardPath } = await server.ssrLoadModule('/src/utils/clusterEntry.ts');

test.after(() => server.close());
const instance = (data, status = 'online') => ({ data, gateway_status: status, runtime_status: status });

test('a verified entry remains locked when services go offline and after reloading saved data', () => {
  const data = JSON.parse(JSON.stringify({ manager_setup: { method: 'connect', connection_verified: true } }));
  assert.deepEqual(clusterEntryState(instance(data, 'offline')), {
    method: 'connect', deploymentId: '', verified: true, needsVerification: false, locked: true,
  });
});

test('a deployed cluster cannot bypass verification even with an explicit stage URL', () => {
  const entry = clusterEntryState(instance({ deployment_id: 'task-1', deploy_source: 'manager-deploy' }));
  assert.equal(entry.method, 'deploy');
  assert.equal(entry.locked, true);
  assert.equal(entry.needsVerification, true);
  assert.equal(entry.deploymentId, 'task-1');
});

test('existing-service entry stays editable until connected, then locks pending persistence', () => {
  const data = { manager_setup: { method: 'connect' } };
  assert.equal(clusterEntryState(instance(data, 'pending')).locked, false);
  assert.equal(clusterEntryState(instance(data)).locked, true);
  assert.equal(clusterEntryState(instance(data)).needsVerification, true);
  const reloaded = clusterEntryState({
    ...instance(data, 'offline'),
    gateway_last_alive: '2026-11-30T02:00:00Z',
    runtime_last_alive: '2026-11-30T02:00:00Z',
  });
  assert.equal(reloaded.locked, true);
  assert.equal(reloaded.needsVerification, true);
});

test('legacy clusters retain their established connection editing and admission path', () => {
  const entry = clusterEntryState(instance({ custom: true }));
  assert.equal(entry.needsVerification, false);
  assert.equal(entry.locked, false);
});

test('deployment resume replaces creation state and preserves template context', () => {
  const context = new URLSearchParams({ stage: '4', instance: 'old', from: 'cluster', templateId: 'agent', returnTo: '/agent-templates' });
  const path = clusterDeploymentWizardPath('task /1', context);
  assert.equal(path, '/configuration-wizard?deployment=task+%2F1&template=agent&returnTo=%2Fagent-templates');
});
