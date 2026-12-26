import { INT32_MAX } from './intBounds';
import type { ServiceConfigTemplate, ServiceConfigTemplateCreateBody } from '../types';

export type RuntimeTemplateForm = {
  template_name: string;
  enabled: boolean;
  description: string;
  namespace: string;
  node_name: string;
  fs_group: string;
  pod_name: string;
  sse_path: string;
  kubeconfig: string;
  /** Raw text of the number boxes, so a cleared box stays empty instead of turning into 0. */
  ready_timeout: string;
  ready_poll_interval: string;
  min_idle_pods: string;
  pod_concurrency: string;
  pod_ttl: string;
  message_timeout: string;
  scope_concurrency: string;
  session_ttl: string;
  volumes_json: string;
  /** Key/value rows for custom Pod labels; empty rows dropped on save. */
  pod_labels_rows: { key: string; value: string }[];
  main_container_id: string;
  sidecar_ids: string[];
  /** initContainer 装配标记（sidecar_ids 的有序子集；列表序 = 启动顺序） */
  init_sidecar_ids: string[];
  periodic_refresh_enabled: boolean;
  /** One HH:MM per row; empty rows dropped on save. */
  periodic_refresh_times: string[];
  periodic_refresh_timezone: string;
};

export type IntFieldProblem = 'missing' | 'range';

/** Bounds mirror the manager-server schema: the upper bound is the integer column limit. */
export function intFieldProblem(text: string, min: number): IntFieldProblem | null {
  if (!text.trim()) return 'missing';
  const value = Number(text);
  return Number.isInteger(value) && value >= min && value <= INT32_MAX ? null : 'range';
}

/** The same mapping is used for saved templates and deployment-file previews. */
export function runtimeTemplateForm(template?: ServiceConfigTemplateCreateBody | ServiceConfigTemplate): RuntimeTemplateForm {
  const int = (value: number | undefined, fallback: number) => String(value ?? fallback);
  return {
    template_name: template?.template_name ?? '',
    enabled: template?.enabled ?? true,
    description: template?.description ?? '',
    namespace: template?.namespace ?? 'default',
    node_name: template?.node_name ?? '',
    fs_group: template?.fs_group != null ? String(template.fs_group) : '',
    pod_name: template?.pod_name ?? 'agentserver',
    sse_path: template?.sse_path ?? '/api/v1/events/stream',
    kubeconfig: template?.kubeconfig ?? '',
    ready_timeout: int(template?.ready_timeout, 300),
    ready_poll_interval: int(template?.ready_poll_interval, 2),
    min_idle_pods: int(template?.min_idle_pods, 0),
    pod_concurrency: int(template?.pod_concurrency, 2),
    pod_ttl: int(template?.pod_ttl, 300),
    message_timeout: int(template?.message_timeout, 600),
    scope_concurrency: int(template?.scope_concurrency, 3),
    session_ttl: int(template?.session_ttl, 60),
    volumes_json: template?.volumes == null ? '' : JSON.stringify(template.volumes, null, 2),
    pod_labels_rows: podLabelsToRows(template?.pod_labels),
    main_container_id: template?.main_container_id ?? '',
    sidecar_ids: [...(template?.sidecar_container_ids ?? [])],
    init_sidecar_ids: [...(template?.init_sidecar_container_ids ?? [])],
    periodic_refresh_enabled: template?.periodic_refresh_enabled ?? false,
    periodic_refresh_times: [...(template?.periodic_refresh_times?.length
      ? template.periodic_refresh_times
      : [''])],
    periodic_refresh_timezone: template?.periodic_refresh_timezone || 'Asia/Shanghai',
  };
}

const HHMM_RE = /^([01]?\d|2[0-3]):([0-5]\d)$/;

export const RESERVED_POD_LABEL_KEYS = new Set(['jiuwenswarm-component', 'app']);
export const FORBIDDEN_POD_LABEL_PREFIXES = new Set(['kubernetes.io', 'k8s.io']);

export function podLabelsToRows(
  labels?: Record<string, string> | null,
): { key: string; value: string }[] {
  if (!labels || typeof labels !== 'object') return [];
  return Object.entries(labels).map(([key, value]) => ({
    key,
    value: value ?? '',
  }));
}

/** Fold editor rows → object. Skips blank rows; reports duplicate / reserved / forbidden prefix. */
export function foldPodLabelRows(
  rows: { key: string; value: string }[],
): {
  labels: Record<string, string>;
  error?: 'duplicate' | 'reserved' | 'forbidden_prefix';
  badKey?: string;
} {
  const labels: Record<string, string> = {};
  for (const row of rows) {
    const key = row.key.trim();
    if (!key && !row.value.trim()) continue;
    if (!key) continue;
    if (RESERVED_POD_LABEL_KEYS.has(key)) {
      return { labels: {}, error: 'reserved', badKey: key };
    }
    const slash = key.indexOf('/');
    if (slash > 0) {
      const prefix = key.slice(0, slash).toLowerCase();
      if (FORBIDDEN_POD_LABEL_PREFIXES.has(prefix)) {
        return { labels: {}, error: 'forbidden_prefix', badKey: key };
      }
    }
    if (Object.prototype.hasOwnProperty.call(labels, key)) {
      return { labels: {}, error: 'duplicate', badKey: key };
    }
    labels[key] = row.value;
  }
  return { labels };
}

/** Normalize wall-clock slots: trim, zero-pad, dedupe, sort. Invalid entries returned separately. */
export function normalizePeriodicRefreshTimes(raw: string[]): {
  times: string[];
  invalid: string[];
} {
  const slots = new Set<string>();
  const invalid: string[] = [];
  for (const item of raw) {
    const text = item.trim();
    if (!text) continue;
    const match = HHMM_RE.exec(text);
    if (!match) {
      invalid.push(text);
      continue;
    }
    slots.add(`${match[1].padStart(2, '0')}:${match[2]}`);
  }
  return { times: [...slots].sort(), invalid };
}

/** Curated IANA list for the timezone combobox (searchable via datalist). */
export const COMMON_TIMEZONES = [
  'Asia/Shanghai',
  'Asia/Hong_Kong',
  'Asia/Tokyo',
  'Asia/Singapore',
  'Asia/Seoul',
  'Asia/Kolkata',
  'Asia/Dubai',
  'Europe/Berlin',
  'Europe/London',
  'Europe/Paris',
  'Europe/Moscow',
  'America/New_York',
  'America/Chicago',
  'America/Denver',
  'America/Los_Angeles',
  'America/Sao_Paulo',
  'Australia/Sydney',
  'Pacific/Auckland',
  'UTC',
] as const;

/** Keep metadata not editable in this form, including deployment provenance. */
export function runtimeTemplateData(data?: Record<string, unknown> | null): Record<string, unknown> | undefined {
  if (!data) return undefined;
  const copy = structuredClone(data);
  const sync = copy.config_sync;
  if (sync && typeof sync === 'object' && !Array.isArray(sync)) {
    // Containers are managed by their catalog or the restore endpoint, never an upsert from this form.
    delete (sync as Record<string, unknown>).containers;
  }
  return copy;
}
