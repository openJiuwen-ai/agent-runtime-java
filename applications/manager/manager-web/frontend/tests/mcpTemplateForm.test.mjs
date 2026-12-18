import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { createServer } from 'vite';

const server = await createServer({
  appType: 'custom', configFile: false, server: { middlewareMode: true, ws: false },
});
after(() => server.close());
const {
  headerRowsFromRecord,
  headersRecordFromEntry,
  headersRecordFromRows,
  parseMcpServersPaste,
} = await server.ssrLoadModule('/src/pages/templates/mcpTemplateForm.ts');

test('header rows round-trip empty and filled records', () => {
  assert.deepEqual(headersRecordFromRows(headerRowsFromRecord({})), null);
  const rows = headerRowsFromRecord({ Authorization: 'Bearer x', 'X-Trace': '1' });
  assert.equal(rows.length, 2);
  assert.deepEqual(headersRecordFromRows(rows), {
    Authorization: 'Bearer x',
    'X-Trace': '1',
  });
  assert.deepEqual(
    headersRecordFromRows([{ id: 1, key: '  ', value: 'ignored' }, { id: 2, key: 'A', value: '' }]),
    { A: '' },
  );
});

test('headersRecordFromEntry prefers headers over auth_headers', () => {
  assert.deepEqual(
    headersRecordFromEntry({
      headers: { Authorization: 'Bearer a' },
      auth_headers: { Authorization: 'Bearer b' },
    }),
    { Authorization: 'Bearer a' },
  );
  assert.deepEqual(
    headersRecordFromEntry({ headers: null, auth_headers: { 'X-Api-Key': 'k' } }),
    { 'X-Api-Key': 'k' },
  );
});

test('parseMcpServersPaste accepts wrapped mcpServers and bare map', () => {
  const wrapped = parseMcpServersPaste(`{
    "mcpServers": {
      "demo-tools": {
        "type": "streamable-http",
        "url": "https://mcp.example.com/mcp",
        "headers": { "Authorization": "Bearer xxx" }
      }
    }
  }`);
  assert.deepEqual(wrapped, {
    name: 'demo-tools',
    transport: 'streamable-http',
    url: 'https://mcp.example.com/mcp',
    headers: { Authorization: 'Bearer xxx' },
  });

  const bare = parseMcpServersPaste(`// 示例
{
  "ops": {
    "transport": "sse",
    "url": "https://sse.example.com/mcp"
  }
}`);
  assert.deepEqual(bare, {
    name: 'ops',
    transport: 'sse',
    url: 'https://sse.example.com/mcp',
  });
});

test('parseMcpServersPaste fills timeout and non-base fields into custom_config', () => {
  const parsed = parseMcpServersPaste(`{
    "mcpServers": {
      "egress-tools": {
        "type": "streamable-http",
        "url": "https://egress.example.com/mcp",
        "timeout_s": 30,
        "dynamic_token_url": "https://sso.example.com/realms/company/protocol/openid-connect/token",
        "ssl_verify": false
      }
    }
  }`);
  assert.equal(parsed.name, 'egress-tools');
  assert.equal(parsed.timeout_s, 30);
  assert.deepEqual(parsed.custom_config, {
    dynamic_token_url: 'https://sso.example.com/realms/company/protocol/openid-connect/token',
    ssl_verify: false,
  });
});

test('parseMcpServersPaste rejects stdio and url-less configs', () => {
  assert.equal(
    parseMcpServersPaste(`{
      "mcpServers": {
        "local": { "type": "stdio", "command": "npx", "args": ["-y", "demo"] }
      }
    }`),
    null,
  );
  assert.equal(
    parseMcpServersPaste(`{ "local": { "command": "python", "args": ["server.py"] } }`),
    null,
  );
  assert.equal(parseMcpServersPaste('{'), null);
  assert.equal(parseMcpServersPaste(''), null);
});
