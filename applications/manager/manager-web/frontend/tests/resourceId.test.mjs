import assert from 'node:assert/strict';
import test from 'node:test';
import { createServer } from 'vite';

const server = await createServer({ configFile: false, server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
try {
  const {
    RESOURCE_ID_MAX_LENGTH,
    sanitizeResourceIdInput,
    isValidOptionalResourceId,
  } = await server.ssrLoadModule('/src/utils/resourceId.ts');

  test('resource id validation and sanitize', () => {
    assert.equal(isValidOptionalResourceId(''), true);
    assert.equal(isValidOptionalResourceId('agent-pool-1'), true);
    assert.equal(isValidOptionalResourceId('bad id'), false);
    assert.equal(isValidOptionalResourceId('a'.repeat(RESOURCE_ID_MAX_LENGTH + 1)), false);
    assert.equal(sanitizeResourceIdInput('Agent Pool/1!'), 'AgentPool1');
    assert.equal(sanitizeResourceIdInput('x'.repeat(RESOURCE_ID_MAX_LENGTH + 20)).length, RESOURCE_ID_MAX_LENGTH);
  });
} finally {
  await server.close();
}
