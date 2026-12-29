import assert from 'node:assert/strict';
import test from 'node:test';
import { createServer } from 'vite';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
const cacheDir = await mkdtemp(join(tmpdir(), 'wizard-resource-test-'));
const server = await createServer({ cacheDir, optimizeDeps: { noDiscovery: true, include: [] }, configFile: false, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
try {
  const { initialWizardResource, runtimePriorityConflict, matchingAttemptResource } = await server.ssrLoadModule('/src/utils/wizardResources.ts');
  const row = { resource_id: 'binding-1', resource_name: 'My runtime', ref_template_id: 'runtime-a', match_expr: '', priority: 3, enabled: true, expires_at: null };
  await test('an explicit template handoff never selects an unrelated existing binding', () => {
    assert.equal(initialWizardResource([row], 'runtime-new'), undefined);
    assert.equal(initialWizardResource([row], 'runtime-a'), row);
    const expired = {...row, resource_id: 'expired', expires_at: '2000-01-01T00:00:00Z'};
    assert.equal(initialWizardResource([expired, row]), row);
  });
  await test('enabled runtime priorities are unique across scopes, and editing excludes own binding', () => {
    assert.equal(runtimePriorityConflict([row], 3), true);
    assert.equal(runtimePriorityConflict([row], 3, 'binding-1'), false);
    assert.equal(runtimePriorityConflict([{ ...row, enabled: false }], 3), false);
  });
  await test('a partial binding retry only reuses its exact resource and preserves server timestamp formatting', () => {
    const attempt = { templateId: 'runtime-a', name: 'My runtime', scope: '', priority: 3, enabled: true, expiresAt: null };
    assert.equal(matchingAttemptResource([row], attempt), row);
    assert.equal(matchingAttemptResource([row], { ...attempt, name: 'Another binding' }), undefined);
    assert.equal(matchingAttemptResource([row], { ...attempt, scope: "user_id in ('bob')" }), undefined);
    assert.equal(matchingAttemptResource([row], { ...attempt, priority: 4 }), undefined);
    const timed = { ...row, expires_at: '2030-01-01T00:00:00+00:00' };
    assert.equal(matchingAttemptResource([timed], { ...attempt, expiresAt: '2030-01-01T00:00:00.000Z' }), timed);
  });
} finally { await server.close(); await rm(cacheDir, { recursive: true, force: true }); }
