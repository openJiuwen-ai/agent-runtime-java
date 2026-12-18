import assert from 'node:assert/strict';
import test from 'node:test';
import { createServer } from 'vite';
const server = await createServer({configFile:false, server:{middlewareMode:true,hmr:false,ws:false},appType:'custom'});
try {
  const { QUOTA_MAX_BYTES, isQuotaBytes } = await server.ssrLoadModule('/src/utils/intBounds.ts');
  test('quota bytes stay within the JS safe integer range', () => {
    assert.equal(QUOTA_MAX_BYTES, Number.MAX_SAFE_INTEGER);
    assert.equal(isQuotaBytes(0), true);
    assert.equal(isQuotaBytes(QUOTA_MAX_BYTES), true);
    assert.equal(isQuotaBytes(QUOTA_MAX_BYTES + 1), false);
    assert.equal(isQuotaBytes(Number.MAX_SAFE_INTEGER + 1), false);
    assert.equal(isQuotaBytes(Number.NaN), false);
    assert.equal(isQuotaBytes(Number.POSITIVE_INFINITY), false);
  });
  test('unlimited sentinel is only allowed when explicitly enabled', () => {
    assert.equal(isQuotaBytes(-1), false);
    assert.equal(isQuotaBytes(-1, true), true);
  });
} finally { await server.close(); }
