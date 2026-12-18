import type { McpEntry, McpRemoteTransport } from '../../types';
import { jsonContentForValidation } from '../../utils/jsonExample';

export interface HeaderRow {
  id: number;
  key: string;
  value: string;
}

const PASTE_BASE_FIELDS = new Set([
  'name', 'transport', 'type', 'url', 'headers', 'auth_headers', 'timeout_s', 'timeout', 'enabled',
  'command', 'args', 'env',
]);

export interface ParsedMcpServersPaste {
  name?: string;
  transport?: McpRemoteTransport;
  url?: string;
  headers?: Record<string, string>;
  timeout_s?: number;
  /** 非基础扩展字段（如 dynamic_token_url），供自定义配置回填。 */
  custom_config?: Record<string, unknown>;
}

let headerRowSeq = 0;

export function newHeaderRow(key = '', value = ''): HeaderRow {
  headerRowSeq += 1;
  return { id: headerRowSeq, key, value };
}

export function headerRowsFromRecord(record: Record<string, string> | null | undefined): HeaderRow[] {
  const entries = Object.entries(record ?? {});
  if (entries.length === 0) return [newHeaderRow()];
  return entries.map(([key, value]) => newHeaderRow(key, value));
}

export function headersRecordFromRows(rows: HeaderRow[]): Record<string, string> | null {
  const entries = rows
    .map((row) => [row.key.trim(), row.value] as const)
    .filter(([key]) => key.length > 0);
  if (entries.length === 0) return null;
  return Object.fromEntries(entries.map(([key, value]) => [key, value ?? '']));
}

/** 从 mcp_entry 取出 headers / auth_headers，供表单回填。 */
export function headersRecordFromEntry(entry: Pick<McpEntry, 'headers' | 'auth_headers'>): Record<string, string> {
  const headers =
    (entry.headers && typeof entry.headers === 'object' ? entry.headers : null) ??
    (entry.auth_headers && typeof entry.auth_headers === 'object' ? entry.auth_headers : null);
  if (!headers) return {};
  return Object.fromEntries(
    Object.entries(headers).map(([key, value]) => [key, value == null ? '' : String(value)]),
  );
}

function normalizePasteTransport(raw: unknown): McpRemoteTransport | undefined {
  const value = String(raw ?? '').trim().toLowerCase();
  if (!value) return undefined;
  if (value === 'sse') return 'sse';
  // http 与 streamable-http 同实现；界面只暴露 streamable-http / sse。
  if (value === 'http' || value === 'streamable_http' || value === 'streamable-http') {
    return 'streamable-http';
  }
  return undefined;
}

/**
 * 粘贴常见 mcpServers JSON（或直接 {name: {...}}）回填表单。
 * 仅接受带 url 的远程配置；stdio / 仅有 command 的配置返回 null。
 */
export function parseMcpServersPaste(raw: string): ParsedMcpServersPaste | null {
  const content = jsonContentForValidation(raw);
  if (!content) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(content);
  } catch {
    return null;
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return null;

  const root = parsed as Record<string, unknown>;
  const serversObj =
    typeof root.mcpServers === 'object' && root.mcpServers !== null && !Array.isArray(root.mcpServers)
      ? (root.mcpServers as Record<string, unknown>)
      : root;

  const firstKey = Object.keys(serversObj)[0];
  if (!firstKey) return null;
  const cfgRaw = serversObj[firstKey];
  if (typeof cfgRaw !== 'object' || cfgRaw === null || Array.isArray(cfgRaw)) return null;
  const cfg = cfgRaw as Record<string, unknown>;

  const rawType = typeof cfg.type === 'string'
    ? cfg.type
    : typeof cfg.transport === 'string'
      ? cfg.transport
      : '';
  const hasUrl = typeof cfg.url === 'string' && cfg.url.trim().length > 0;
  if (rawType.toLowerCase() === 'stdio' || (!hasUrl && typeof cfg.command === 'string')) {
    return null;
  }
  if (!hasUrl) return null;

  const transport = normalizePasteTransport(rawType) ?? 'streamable-http';
  const result: ParsedMcpServersPaste = {
    name: firstKey,
    transport,
    url: String(cfg.url).trim(),
  };

  const headersRaw = cfg.headers;
  if (typeof headersRaw === 'object' && headersRaw !== null && !Array.isArray(headersRaw)) {
    result.headers = Object.fromEntries(
      Object.entries(headersRaw as Record<string, unknown>).map(([key, value]) => [
        key,
        value == null ? '' : String(value),
      ]),
    );
  }

  const timeoutRaw = cfg.timeout_s ?? cfg.timeout;
  if (typeof timeoutRaw === 'number' && Number.isFinite(timeoutRaw) && timeoutRaw > 0) {
    result.timeout_s = timeoutRaw;
  }

  const extras = Object.fromEntries(
    Object.entries(cfg).filter(([key]) => !PASTE_BASE_FIELDS.has(key)),
  );
  if (Object.keys(extras).length > 0) {
    result.custom_config = extras;
  }

  return result;
}
