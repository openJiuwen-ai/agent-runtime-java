import i18n from '../i18n';
import { clearFederationSession, setFederationToken } from '../auth/federation/session';
import type { FederationConfiguration, FederationConnection } from '../auth/federation/types';
import type {
  CreateInstanceBody,
  UpdateInstanceBody,
  EmbeddingTemplate,
  EmbeddingTemplateCreateBody,
  EmbeddingTemplateUpdateBody,
  ExtensionConfigTemplate,
  ExtensionConfigTemplateCreateBody,
  ExtensionConfigTemplateUpdateBody,
  InstanceComponentStatus,
  InstanceDetail,
  InstanceSummary,
  ManagerWsStatus,
  ModelTemplate,
  ModelTemplateCreateBody,
  ModelTemplateUpdateBody,
  PageResult,
  ExpertPackageTemplate,
  ExpertPackageTemplateCreateBody,
  ExpertPackageTemplateUpdateBody,
  SkillPrebuiltTemplate,
  SkillPrebuiltTemplateCreateBody,
  SkillPrebuiltTemplateUpdateBody,
  McpTemplate,
  McpTemplateCreateBody,
  McpTemplateUpdateBody,
  SourceConfigTemplateUpdateBody,
  SourceConfigTemplateCreateBody,
  SourceConfigTemplate,
  PermissionsTemplate,
  PermissionsTemplateCreateBody,
  PermissionsTemplateUpdateBody,
  ExecutionGuardTemplate,
  ExecutionGuardTemplateCreateBody,
  ExecutionGuardTemplateUpdateBody,
  AdvancedConfigTemplate,
  AdvancedConfigTemplateCreateBody,
  AdvancedConfigTemplateUpdateBody,
  A2uiTemplate,
  A2uiTemplateCreateBody,
  A2uiTemplateUpdateBody,
  RecommendationTemplate,
  RecommendationTemplateCreateBody,
  RecommendationTemplateUpdateBody,
  ReactTemplate,
  ReactTemplateCreateBody,
  ReactTemplateUpdateBody,
  ServiceConfigTemplate,
  ServiceConfigTemplateCreateBody,
  ServiceConfigTemplateUpdateBody,
  ContainerTemplate,
  ContainerTemplateCreateBody,
  ContainerTemplateUpdateBody,
  ResponseModel,
  LogMaskingRule,
  LogMaskingRuleCreateBody,
  LogMaskingRuleUpdateBody,
  ListItemsResult,
  LoggingConfig,
  LoggingConfigUpsertBody,
  ContentMaskingConfig,
  ContentMaskingConfigUpsertBody,
  CronPolicy,
  CronPolicyUpsertBody,
  UserPreferenceDefault,
  UserPreferenceDefaultUpsertBody,
  ModelResponseLanguageDefault,
  ModelResponseLanguageDefaultUpsertBody,
  PackageCatalog,
  AuditLogConfig,
  AuditLogConfigUpsertBody,
  WorkspaceQuotaPolicy,
  WorkspaceQuotaPolicyCreateBody,
  WorkspaceQuotaPolicyPatchBody,
  WorkspaceQuotaUsageListResult,
  WorkspaceQuotaUsageStatus,
  TeamQuotaPolicy,
  TeamQuotaPolicyListResult,
  TeamQuotaPolicyUpsertBody,
  TeamQuotaUsageListResult,
  TeamSwarmflowPolicy,
  TeamSwarmflowPolicyListResult,
  TeamSwarmflowPolicyUpsertBody,
  A2AOutboundTemplate,
  A2ADiscoveryCandidate,
  A2ADiscoverySettings,
  A2AOutboundTemplateCreateBody,
  A2AOutboundTemplateUpdateBody,
  A2AAccessPolicyTemplate,
  A2AAccessPolicyTemplateBody,
  CreateDeploymentBody,
  DeploymentCreateResult,
  DeploymentDefaults,
  DeploymentLogChunk,
  DeploymentTaskDetail,
  DeploymentTaskSummary,
} from '../types';

// 平台管理 API(claw_manager) 与 认证/目录 API(独立认证服务) 两个反代前缀。
function browserSafeBase(value: string | undefined, fallback: string): string {
  const candidate = (value ?? fallback).trim().replace(/\/$/, '');
  // API 请求必须经过 Manager Web 的同源反代；Kubernetes Service DNS 对浏览器不可见。
  if (candidate === fallback || candidate.startsWith(`${fallback}/`)) return candidate;
  if (typeof window !== 'undefined') {
    try {
      const url = new URL(candidate, window.location.origin);
      if (url.origin === window.location.origin && (url.pathname === fallback || url.pathname.startsWith(`${fallback}/`))) {
        return url.pathname.replace(/\/$/, '') || fallback;
      }
    } catch { /* 回退到同源前缀 */ }
    return fallback;
  }
  return candidate;
}

const API_BASE = browserSafeBase(import.meta.env.VITE_API_BASE, '/api');
const IDP_BASE = browserSafeBase(import.meta.env.VITE_IDP_BASE, '/idp');

// ---------- 认证 token（access JWT + refresh，localStorage 持久化）----------
const ACCESS_KEY = 'openjiuwen_access_token';
const REFRESH_KEY = 'openjiuwen_refresh_token';
let accessToken: string | null = localStorage.getItem(ACCESS_KEY);
let refreshToken: string | null = localStorage.getItem(REFRESH_KEY);
let unauthorizedHandler: (() => void) | null = null;

export function setTokens(access: string | null, refresh?: string | null): void {
  accessToken = access;
  if (access) localStorage.setItem(ACCESS_KEY, access);
  else localStorage.removeItem(ACCESS_KEY);
  if (refresh !== undefined) {
    refreshToken = refresh;
    if (refresh) localStorage.setItem(REFRESH_KEY, refresh);
    else localStorage.removeItem(REFRESH_KEY);
  }
}
export function clearTokens(): void {
  setTokens(null, null);
  clearFederationSession();
}
export function getAccessToken(): string | null {
  return accessToken;
}
export function hasSession(): boolean {
  return !!accessToken;
}
/** 注册"会话失效(401)"回调：由 AuthProvider 设置为登出并回到登录页。 */
export function setUnauthorizedHandler(fn: (() => void) | null): void {
  unauthorizedHandler = fn;
}

interface FastApiValidationErrorItem {
  type?: string;
  loc?: unknown[];
  msg?: string;
  ctx?: Record<string, unknown>;
}

/** 结构化业务错误 detail：`{ code, message, ... }`。 */
export interface ApiErrorDetailObject {
  code?: string;
  message?: string;
  [key: string]: unknown;
}

const VALIDATION_TYPE_KEYS: Record<string, string> = {
  // int_parsing_size 不是格式错误，而是数值过大（如 JSON 指数形式或超长数字串），
  // 用“数值过大”避免误导用户。
  int_parsing_size: 'errors.validation.numberTooLarge',
  int_parsing: 'errors.validation.invalidInteger',
  int_type: 'errors.validation.invalidInteger',
  int_from_float: 'errors.validation.invalidInteger',
  float_parsing: 'errors.validation.invalidNumber',
  float_type: 'errors.validation.invalidNumber',
  finite_number: 'errors.validation.invalidNumber',
  missing: 'errors.validation.required',
};

/**
 * TODO(error-code): 后端错误码协议落地后，优先按稳定 code 本地化；
 * 当前按 Pydantic `type` 做兼容映射，未知类型才回退到原始 `msg`。
 */
function localizeValidationItem(item: FastApiValidationErrorItem): string {
  const type = String(item.type || '');
  const key = VALIDATION_TYPE_KEYS[type];
  if (key) return i18n.t(key);

  if (type === 'less_than_equal' && typeof item.ctx?.le === 'number') {
    return i18n.t('errors.validation.maxValue', { max: item.ctx.le });
  }
  if (type === 'greater_than_equal' && typeof item.ctx?.ge === 'number') {
    return i18n.t('errors.validation.minValue', { min: item.ctx.ge });
  }

  return String(item.msg || '').trim().replace(/^Value error,\s*/i, '');
}

/** 将 FastAPI / Pydantic 的 detail（string | object[]）转为可读文案。 */
export function formatApiErrorDetail(detail: unknown): string {
  if (detail == null) return '';
  if (typeof detail === 'string') return detail.trim();
  if (Array.isArray(detail)) {
    const messages = detail
      .map((item) => {
        if (typeof item === 'string') return item.trim();
        if (item && typeof item === 'object' && 'msg' in item) {
          return localizeValidationItem(item as FastApiValidationErrorItem);
        }
        return '';
      })
      .filter(Boolean);
    return messages.join(', ') || i18n.t('errors.validationFailed');
  }
  if (typeof detail === 'object') {
    const obj = detail as ApiErrorDetailObject;
    if (typeof obj.message === 'string' && obj.message.trim()) return obj.message.trim();
    if (typeof obj.msg === 'string' && String(obj.msg).trim()) return String(obj.msg).trim();
  }
  return String(detail);
}

/** 从错误 body 提取稳定错误码（若有）。 */
export function apiErrorCode(detail: unknown): string | undefined {
  if (!detail || typeof detail !== 'object' || Array.isArray(detail)) return undefined;
  const code = (detail as ApiErrorDetailObject).code;
  return typeof code === 'string' && code.trim() ? code.trim() : undefined;
}

export class ApiError extends Error {
  /** 后端业务错误码（如 resource_id_already_exists）；无则 undefined */
  readonly code?: string;

  constructor(public status: number, public detail: string, public raw?: unknown) {
    super(detail || `HTTP ${status}`);
    this.name = 'ApiError';
    const body = raw && typeof raw === 'object' ? (raw as { detail?: unknown }).detail : undefined;
    this.code = apiErrorCode(body);
  }
}

/** 与 Manager Web i18n 对齐的请求语言头。 */
function requestLanguageHeaders(): Record<string, string> {
  const lang = (i18n.language || 'zh').toLowerCase().startsWith('zh') ? 'zh-CN' : 'en';
  return {
    'Accept-Language': lang,
    'X-Language': lang.startsWith('zh') ? 'zh' : 'en',
  };
}

interface RequestOptions {
  method?: string;
  body?: unknown;
  headers?: Record<string, string>;
  query?: Record<string, string | number | boolean | null | undefined | string[]>;
}

function buildQuery(query?: RequestOptions['query']) {
  if (!query) return '';
  const usp = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    if (Array.isArray(v)) {
      // 数组 → 重复参数（后端 FastAPI Query(list) 读 ?k=a&k=b）。
      for (const item of v) if (item !== '') usp.append(k, String(item));
    } else {
      usp.append(k, String(v));
    }
  }
  const s = usp.toString();
  return s ? `?${s}` : '';
}

/** 用 refresh token 续期一次（成功则写入新 token）。 */
async function tryRefresh(): Promise<boolean> {
  if (!refreshToken) return false;
  try {
    const resp = await fetch(`${IDP_BASE}/v1/auth/refresh?surface=manager`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refresh_token: refreshToken }),
    });
    if (!resp.ok) return false;
    const t = (await resp.json()) as TokenResponse;
    setTokens(t.access_token, t.refresh_token);
    return true;
  } catch {
    return false;
  }
}

function resolveRequestUrl(base: string, path: string, query: string): string {
  // 浏览器永远只能访问当前 Manager Web 的同源反代；Kubernetes Service DNS
  // 只允许由 Manager Web/Vite 服务端使用，绝不能泄漏到浏览器。
  if (typeof window === 'undefined') return `${base}${path}${query}`;
  const prefix = base.includes('/idp') ? '/idp' : '/api';
  return `${window.location.origin}${prefix}${path}${query}`;
}

async function requestCore<T>(
  base: string, path: string, opts: RequestOptions, unwrap: boolean, retried = false,
): Promise<T> {
  // Read the latest tokens if another management tab renewed the session.
  accessToken = localStorage.getItem(ACCESS_KEY);
  refreshToken = localStorage.getItem(REFRESH_KEY);
  const url = resolveRequestUrl(base, path, buildQuery(opts.query));
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...requestLanguageHeaders(),
    ...opts.headers,
  };
  if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
  const init: RequestInit = { method: opts.method ?? 'GET', headers };
  if (opts.body !== undefined) init.body = JSON.stringify(opts.body);

  let resp: Response;
  try {
    resp = await fetch(url, init);
  } catch (e) {
    throw new ApiError(0, `network error: ${(e as Error).message}`);
  }

  // 会话失效：401 且不是 token/refresh 端点 → 先试 refresh 续期重试一次,失败再全局登出。
  if (
    resp.status === 401 && accessToken && !retried &&
    !path.includes('/auth/token') && !path.includes('/auth/refresh')
  ) {
    if (await tryRefresh()) return requestCore<T>(base, path, opts, unwrap, true);
    unauthorizedHandler?.();
  }

  let json: unknown = null;
  const text = await resp.text();
  if (text) {
    try { json = JSON.parse(text); } catch { /* 非 JSON 响应 */ }
  }
  if (!resp.ok) {
    const rawDetail =
      json && typeof json === 'object' && 'detail' in (json as Record<string, unknown>)
        ? (json as { detail: unknown }).detail
        : undefined;
    throw new ApiError(resp.status, formatApiErrorDetail(rawDetail) || resp.statusText, json);
  }
  // manager API 返回 ResponseModel<T> 包装；认证服务返回原始 JSON(unwrap=false)。
  if (unwrap && json && typeof json === 'object' && 'code' in (json as Record<string, unknown>) && 'data' in (json as Record<string, unknown>)) {
    const wrapped = json as ResponseModel<T>;
    if (wrapped.code !== 200) {
      throw new ApiError(resp.status, wrapped.message || 'unknown error', json);
    }
    return wrapped.data as T;
  }
  return json as T;
}

/** 平台管理 API(claw_manager, /api)——拆 ResponseModel。 */
function http<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  return requestCore<T>(API_BASE, path, opts, true);
}
/** 认证/目录 API(独立认证服务, /idp)——原始 JSON。 */
function idpHttp<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  return requestCore<T>(IDP_BASE, path, opts, false);
}

/**
 * IAM 写操作成功后回收团队配额（B1）。
 *
 * 管理面通过 Manager Server 转发 IAM 请求。前端在删组织/删用户/移出成员/改组织成功后主动调用 reclaim 接口。
 * 只做后台触发：失败仅记录日志，不阻塞也不影响已经完成的主操作。
 */
function reclaimTeams(path: string): void {
  void http<unknown>(path, { method: 'POST' }).catch((error) => {
    console.warn(`[reclaim-teams] ${path} failed`, error);
  });
}

// ---------- System ----------

export const SystemApi = {
  health: () => http<{ status: string }>('/health'),
  developmentMode: () => http<{ offline: boolean }>('/dev-mode'),
  managerWsStatus: () => http<ManagerWsStatus>('/manager-ws/status'),
};

// ---------- Auth ----------

export interface AuthUser {
  user_id: string;
  display_name: string;
  /** @deprecated 不再参与权限；仅兼容旧 /me 字段 */
  is_admin?: boolean;
  status: string;
  groups?: string[];
  role_ids?: string[];
  permissions?: string[];
  manager_access?: boolean;
  is_platform_admin?: boolean;
}
export interface AuthzSelf {
  user_id: string;
  role_ids: string[];
  permissions: string[];
  manager_access: boolean;
  is_platform_admin: boolean;
}
export interface TokenResponse {
  access_token: string;
  token_type: string;
  expires_in: number;
  refresh_token: string;
  federation?: {
    connection_id: string;
    user_id: string;
    access_token: string;
    token_type: string;
  };
}

export type { FederationConnection } from '../auth/federation/types';

async function withManagerAuthorization(user: AuthUser): Promise<AuthUser> {
  const authz = await http<AuthzSelf>('/v1/authz/me');
  return {
    ...user,
    role_ids: authz.role_ids,
    permissions: authz.permissions,
    manager_access: authz.manager_access,
    is_platform_admin: authz.is_platform_admin,
  };
}

function coerceRuntimeBool(raw: unknown): boolean {
  const text = String(raw ?? '').trim().toLowerCase();
  return text === 'true' || text === '1' || text === 'yes' || text === 'on';
}

/** 用户空间配额特性是否开启（默认关闭；读 index.html 注入的 ``window.__WORKSPACE_QUOTA_ENABLED__``）。 */
export function isWorkspaceQuotaEnabled(_user?: AuthUser | null): boolean {
  return coerceRuntimeBool(
    typeof window !== 'undefined' ? window.__WORKSPACE_QUOTA_ENABLED__ : undefined,
  );
}

/** 审批中心随管理面常显；具体菜单与操作仍由 approval:read 等权限控制。 */
export function isApprovalEnabled(_user?: AuthUser | null): boolean {
  return true;
}

/** 配额权限码。 */
export function isQuotaPermission(permissionId: string): boolean {
  return permissionId.startsWith('quota:');
}

/** 审批权限码。 */
export function isApprovalPermission(permissionId: string): boolean {
  return permissionId.startsWith('approval:');
}

/**
 * 角色权限 UI 是否展示该权限码。
 * - ``quota:*``：仅 ``WORKSPACE_QUOTA_ENABLED`` 开启时可见（不影响 Skill 审批）
 * - ``approval:*``：配额或 Skill 上传审批任一开启时可见
 */
export function isRolePermissionVisible(permissionId: string): boolean {
  if (isQuotaPermission(permissionId)) return isWorkspaceQuotaEnabled();
  if (isApprovalPermission(permissionId)) return isApprovalEnabled();
  return true;
}

export function hasPermission(user: AuthUser | null, permissionId: string): boolean {
  return !!user?.permissions?.includes(permissionId);
}

export function isPlatformAdmin(user: AuthUser | null): boolean {
  return !!user?.is_platform_admin
    || !!user?.role_ids?.includes('platform_admin');
}

export function canAccessManager(user: AuthUser | null): boolean {
  return !!user?.manager_access || isPlatformAdmin(user);
}

// 认证全部走独立认证服务(经 /idp 反代)。claw_manager 不再有登录端点。
export const AuthApi = {
  /** OAuth2 密码流：表单 POST /token → 存 access+refresh，再取 /me 返回用户。 */
  login: async (username: string, password: string): Promise<AuthUser> => {
    const body = new URLSearchParams({ username, password });
    const resp = await fetch(`${IDP_BASE}/v1/auth/token?surface=manager`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body,
    });
    if (!resp.ok) {
      let detail = resp.statusText;
      try {
        const j = (await resp.json()) as { detail?: unknown };
        detail = formatApiErrorDetail(j?.detail) || detail;
      } catch { /* 非 JSON */ }
      throw new ApiError(resp.status, detail);
    }
    const t = (await resp.json()) as TokenResponse;
    localStorage.removeItem('openjiuwen_oidc_connection');
    localStorage.removeItem('openjiuwen_oidc_renew');
    setTokens(t.access_token, t.refresh_token);
    setFederationToken(t.federation);
    return withManagerAuthorization(await idpHttp<AuthUser>('/v1/auth/me'));
  },
  federationConnections: () =>
    idpHttp<{ connections: FederationConnection[] }>('/v1/auth/federation/connections?surface=manager'),
  federationConfiguration: (connectionId: string) =>
    idpHttp<FederationConfiguration>(`/v1/auth/federation/${encodeURIComponent(connectionId)}/configuration?surface=manager`),
  refreshFederationHandoff: (connectionId: string, token: string) =>
    idpHttp<NonNullable<TokenResponse['federation']>>(`/v1/auth/federation/${encodeURIComponent(connectionId)}/token-handoff`, {
      method: 'POST', body: {}, headers: { 'X-User-Token': `Bearer ${token}` },
    }),
  confirmFederationToken: async (connectionId: string, token: string): Promise<AuthUser> => {
    // This endpoint authenticates the customer JWT, not a platform JWT.
    const response = await fetch(`${IDP_BASE}/v1/auth/federation/${encodeURIComponent(connectionId)}/token-login?surface=manager`, {
      method: 'POST', credentials: 'same-origin',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: '{}',
    });
    if (!response.ok) throw new ApiError(response.status, 'federation_failed');
    const bundle = await response.json() as TokenResponse;
    setTokens(bundle.access_token, bundle.refresh_token);
    setFederationToken(bundle.federation);
    try {
      return await withManagerAuthorization(await idpHttp<AuthUser>('/v1/auth/me'));
    } catch (error) {
      clearTokens();
      throw error;
    }
  },
  beginFederatedLogin: (connectionId: string): void => {
    const connection = encodeURIComponent(connectionId);
    window.location.assign(
      `${IDP_BASE}/v1/auth/federation/${connection}/login?surface=manager&return_to=${encodeURIComponent('/auth')}`,
    );
  },
  exchangeFederationCode: async (code: string): Promise<AuthUser> => {
    const t = await idpHttp<TokenResponse>('/v1/auth/federation/exchange?surface=manager', {
      method: 'POST',
      body: { code },
    });
    setTokens(t.access_token, t.refresh_token);
    setFederationToken(t.federation);
    return withManagerAuthorization(await idpHttp<AuthUser>('/v1/auth/me'));
  },
  me: async () => withManagerAuthorization(await idpHttp<AuthUser>('/v1/auth/me')),
  myOrgs: async () => {
    const data = await idpHttp<{ orgs: Org[] }>('/v1/auth/me/orgs');
    return { orgs: excludeNoOrgItems(data.orgs) };
  },
  logout: async (): Promise<boolean> => {
    try {
      if (refreshToken) {
        await idpHttp('/v1/auth/logout', { method: 'POST', body: { refresh_token: refreshToken } });
      }
    } catch { /* 忽略登出请求错误 */ }
    clearTokens();
    try {
      const { endBrowserSession } = await import('../auth/federation/client');
      return await endBrowserSession();
    } catch { /* Platform logout completes even when the external IdP is unavailable. */ }
    return false;
  },
};

// ---------- IAM（组织 / 用户 / Agent 配置模板）----------

export interface Org {
  group_id: string;
  display_name: string;
  status: string;
  created_at: string | null;
  updated_at: string | null;
}
export interface IamUser {
  user_id: string;
  username?: string | null;
  identity_provider?: 'local' | 'federated' | string;
  display_name: string;
  /** @deprecated 目录字段保留，不参与权限展示 */
  is_admin?: boolean;
  status: string;
  created_at: string | null;
  updated_at: string | null;
  group_ids?: string[];
}

export interface PermissionDefinition {
  permission_id: string;
  name: string;
  description: string | null;
  resource_type: string;
  action: string;
  scope: string;
  enabled: boolean;
}

export interface AuthzRole {
  role_id: string;
  name: string;
  description: string | null;
  scope: string;
  is_system: boolean;
  enabled: boolean;
  permission_ids: string[];
  user_ids: string[];
  assignee_count: number;
  created_at: string | null;
  updated_at: string | null;
}

/** 对应 authz_role_user 表一行 */
export interface AuthzRoleUser {
  role_id: string;
  user_id: string;
  granted_by: string | null;
  expires_at: string | null;
  created_at: string | null;
  created_by: string | null;
  updated_at: string | null;
  updated_by: string | null;
}

export const AuthzApi = {
  permissions: (params?: {
    enabled?: boolean;
    scope?: 'admin' | 'user';
    search?: string;
  }) => http<{ items: PermissionDefinition[] }>('/v1/authz/permissions', { query: params }),
  roles: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    scope?: 'admin' | 'user';
    search?: string;
    sort_by?: 'name' | 'description' | 'updated_at' | 'role_id';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<AuthzRole>>('/v1/authz/roles', { query: params }),
  getRole: (roleId: string) =>
    http<AuthzRole>(`/v1/authz/roles/${encodeURIComponent(roleId)}`),
  createRole: (body: {
    role_id: string;
    name: string;
    description?: string | null;
    scope: 'admin' | 'user';
    permission_ids: string[];
  }) => http<AuthzRole>('/v1/authz/roles', { method: 'POST', body }),
  updateRole: (
    roleId: string,
    body: {
      name?: string;
      description?: string | null;
      scope?: 'admin' | 'user';
      enabled?: boolean;
      permission_ids?: string[];
    },
  ) => http<AuthzRole>(`/v1/authz/roles/${encodeURIComponent(roleId)}`, {
    method: 'PATCH',
    body,
  }),
  deleteRole: (roleId: string) =>
    http<{ role_id: string; deleted: boolean }>(
      `/v1/authz/roles/${encodeURIComponent(roleId)}`,
      { method: 'DELETE' },
    ),
  roleUsers: (roleId: string, params?: {
    page?: number;
    page_size?: number;
    search?: string;
    sort_by?: 'user_id' | 'granted_by' | 'expires_at' | 'created_at' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<AuthzRoleUser>>(
    `/v1/authz/roles/${encodeURIComponent(roleId)}/users`,
    { query: params },
  ),
  assignUsers: (roleId: string, body: {
    user_ids: string[];
    expires_at?: string | null;
  }) => http<AuthzRole>(`/v1/authz/roles/${encodeURIComponent(roleId)}/users`, {
    method: 'POST',
    body,
  }),
  replaceUsers: (roleId: string, user_ids: string[]) =>
    http<AuthzRole>(`/v1/authz/roles/${encodeURIComponent(roleId)}/users`, {
      method: 'PUT',
      body: { user_ids },
    }),
};

export interface ApprovalRecord {
  record_id: string;
  order_num: string;
  operator_id: string;
  action: 'approve' | 'reject' | 'cancel' | 'install';
  comment: string | null;
  created_at: string | null;
}

export interface ApprovalOrder {
  order_num: string;
  business_type: string;
  title: string;
  status: 'pending' | 'approved' | 'rejected' | 'cancelled' | 'expired';
  applicant_id: string;
  approver_id: string | null;
  group_id: string;
  bot_id: string;
  cluster_id: string;
  reason?: string;
  created_at: string | null;
  updated_at: string | null;
  /** 审批单失效时间；为空表示不过期（历史单据）。 */
  expires_at?: string | null;
  /** 列表与详情都返回；前端按业务类型本地化渲染标题。 */
  apply_data?: ApprovalQuotaApplyData | ApprovalSkillUploadApplyData | Record<string, unknown>;
}

export interface ApprovalQuotaApplyData {
  workspace_key: string;
  current_limit_bytes: number;
  requested_limit_bytes: number;
  used_bytes: number;
  usage_percent: number;
  source_policy_id: string;
}

export interface ApprovalSkillUploadApplyData {
  upload_id: string;
  skill_name: string;
  skill_version?: string | null;
  /** 原始包在 stage 时的保留截止时间（声明值，仅用于展示）。 */
  stage_expires_at?: string | null;
  package: {
    filename?: string;
    /** 对象存储中的原始包键；manager 按它直读。 */
    object_key?: string;
    sha256?: string;
    size_bytes?: number;
  };
}

export interface ApprovalQuotaResultData {
  policy_id: string;
  limit_bytes: number;
  sync_status: 'success' | 'failed';
  sync_detail?: string | null;
}

export interface ApprovalSkillPreviewFile {
  path: string;
  size: number;
  kind: 'text' | 'image' | 'binary';
}

export interface ApprovalSkillPreview {
  order_num: string;
  skill_name: string;
  skill_version: string | null;
  description: string | null;
  expires_at: string | null;
  skill_md: string;
  skill_md_truncated: boolean;
  files: ApprovalSkillPreviewFile[];
}

export interface ApprovalDetail extends ApprovalOrder {
  reason: string;
  apply_data:
    | ApprovalQuotaApplyData
    | ApprovalSkillUploadApplyData
    | Record<string, unknown>;
  result_data: ApprovalQuotaResultData | Record<string, unknown> | null;
  finished_at: string | null;
  records: ApprovalRecord[];
}

export const ApprovalApi = {
  list: (params?: {
    business_type?: string;
    view?: 'todo' | 'mine';
    status?: ApprovalOrder['status'];
    group_id?: string;
    /** 匹配单号、标题、申请说明 */
    search?: string;
  }) => http<{ items: ApprovalOrder[] }>('/v1/approvals', { query: params }),
  get: (orderNum: string) =>
    http<ApprovalDetail>(`/v1/approvals/${encodeURIComponent(orderNum)}`),
  act: (orderNum: string, action: 'approve' | 'reject', comment?: string) =>
    http<{
      order_num: string;
      status: string;
      policy_id?: string | null;
      result_data?: Record<string, unknown>;
    }>(
      `/v1/approvals/${encodeURIComponent(orderNum)}/actions`,
      { method: 'POST', body: { action, comment } },
    ),
  /** 下载技能上传审批单里的原始包；由 Manager 代理拉取并校验 sha256。 */
  downloadSkillPackage: async (
    orderNum: string,
  ): Promise<{ blob: Blob; filename: string }> => {
    const path = `/v1/approvals/${encodeURIComponent(orderNum)}/skill-package`;
    const url = resolveRequestUrl(API_BASE, path, '');
    const headers: Record<string, string> = {};
    if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
    let response = await fetch(url, { headers });
    if (response.status === 401 && accessToken && await tryRefresh()) {
      if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
      response = await fetch(url, { headers });
    }
    if (!response.ok) {
      const text = await response.text();
      let detail: unknown = response.statusText;
      try { detail = (JSON.parse(text) as { detail?: unknown }).detail ?? detail; } catch { /* noop */ }
      throw new ApiError(response.status, formatApiErrorDetail(detail));
    }
    const disposition = response.headers.get('Content-Disposition') || '';
    const encoded = disposition.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
    const plain = disposition.match(/filename="?([^";]+)"?/i)?.[1];
    let filename = `${orderNum}.zip`;
    if (encoded) {
      try { filename = decodeURIComponent(encoded); } catch { /* 保底单号 */ }
    } else if (plain) {
      filename = plain;
    }
    return { blob: await response.blob(), filename };
  },
  /** 管理面只读预览：元数据 + SKILL.md + 文件清单。 */
  previewSkillPackage: (orderNum: string) =>
    http<ApprovalSkillPreview>(
      `/v1/approvals/${encodeURIComponent(orderNum)}/skill-preview`,
    ),
  /** 读取原包内的单个文件；由 Manager 内存解包后返回，不在浏览器暴露对象存储。 */
  previewSkillPackageFile: async (
    orderNum: string,
    path: string,
  ): Promise<{ blob: Blob; truncated: boolean }> => {
    const url = resolveRequestUrl(
      API_BASE,
      `/v1/approvals/${encodeURIComponent(orderNum)}/skill-preview/file`,
      `?path=${encodeURIComponent(path)}`,
    );
    const headers: Record<string, string> = {};
    if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
    let response = await fetch(url, { headers });
    if (response.status === 401 && accessToken && await tryRefresh()) {
      if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
      response = await fetch(url, { headers });
    }
    if (!response.ok) {
      const text = await response.text();
      let detail: unknown = response.statusText;
      try { detail = (JSON.parse(text) as { detail?: unknown }).detail ?? detail; } catch { /* noop */ }
      throw new ApiError(response.status, formatApiErrorDetail(detail));
    }
    return {
      blob: await response.blob(),
      truncated: response.headers.get('X-Preview-Truncated') === '1',
    };
  },
};
export type MatchExpr = string | string[];
/** instance_agent_resource 表一行（授权即实例化）。 */
export interface InstanceAgentResource {
  id: number;
  cluster_id: string;
  resource_id: string;
  resource_name: string | null;
  resource_desc: string | null;
  ref_template_id: string;
  match_expr: MatchExpr;
  granted_by: string | null;
  expires_at: string | null;
  enabled: boolean;
  data: Record<string, unknown> | null;
  created_at: string | null;
  updated_at: string | null;
}
/** @deprecated 使用 InstanceAgentResource */
export type InstanceAgentResourceRecord = InstanceAgentResource;
export interface AgentTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description: string | null;
  template_ref: Record<string, string[]>;
  enabled: boolean;
  data: Record<string, unknown> | null;
  reference_count?: number;
  created_at: string | null;
  updated_at: string | null;
}
/** @deprecated 使用 AgentTemplate */
export type Bot = AgentTemplate;
interface IamPaged<T> {
  items: T[];
  total: number;
  page: number;
  page_size: number;
}

/** 无组织保留组的 group_id（与后端 NO_ORG_GROUP_ID 一致）。后台仍管理，前端列表/选择器不展示。 */
export const NO_ORG_GROUP_ID = '__none__';

export function isNoOrgGroupId(groupId: string | null | undefined): boolean {
  return !groupId || groupId === NO_ORG_GROUP_ID;
}

function excludeNoOrgItems<T extends { group_id: string }>(items: T[] | undefined | null): T[] {
  return (items ?? []).filter((item) => !isNoOrgGroupId(item.group_id));
}

function excludeNoOrgPage(data: IamPaged<Org>): IamPaged<Org> {
  const rawItems = data.items ?? [];
  const items = excludeNoOrgItems(rawItems);
  const removed = rawItems.length - items.length;
  return {
    ...data,
    items,
    total: Math.max(0, (data.total ?? rawItems.length) - removed),
  };
}

export const OrgApi = {
  list: async (params?: {
    page?: number;
    page_size?: number;
    search?: string;
    status?: string;
    sort_by?: 'group_id' | 'display_name' | 'status' | 'created_at' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => {
    const data = await idpHttp<IamPaged<Org>>('/v1/orgs/', {
      query: { page: 1, page_size: 200, ...params },
    });
    return excludeNoOrgPage(data);
  },
  create: (body: { group_id?: string; display_name: string }) => idpHttp<Org>('/v1/orgs/', { method: 'POST', body }),
  get: (gid: string) => idpHttp<Org>(`/v1/orgs/${encodeURIComponent(gid)}`),
  update: (gid: string, body: { display_name?: string; status?: string }) =>
    idpHttp<Org>(`/v1/orgs/${encodeURIComponent(gid)}`, { method: 'PATCH', body }),
  remove: async (gid: string) => {
    const result = await idpHttp<{ deleted: boolean }>(`/v1/orgs/${encodeURIComponent(gid)}`, { method: 'DELETE' });
    reclaimTeams(`/v1/orgs/${encodeURIComponent(gid)}/reclaim-teams`);
    return result;
  },
  listMembers: (gid: string) => idpHttp<{ users: IamUser[] }>(`/v1/orgs/${encodeURIComponent(gid)}/members`),
  addMembers: (gid: string, user_ids: string[]) =>
    idpHttp<{ added: string[] }>(`/v1/orgs/${encodeURIComponent(gid)}/members`, { method: 'POST', body: { user_ids } }),
  removeMember: async (gid: string, userId: string) => {
    const result = await idpHttp<{ removed: boolean }>(
      `/v1/orgs/${encodeURIComponent(gid)}/members/${encodeURIComponent(userId)}`,
      { method: 'DELETE' },
    );
    reclaimTeams(`/v1/users/${encodeURIComponent(userId)}/reclaim-teams`);
    return result;
  },
};

export const UserApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    search?: string;
    status?: string;
    sort_by?: 'user_id' | 'display_name' | 'status' | 'created_at' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) =>
    idpHttp<IamPaged<IamUser>>('/v1/users/', {
      query: { page: 1, page_size: 200, ...params },
    }),
  get: (id: string) => idpHttp<IamUser>(`/v1/users/${encodeURIComponent(id)}`),
  create: (body: { user_id?: string; display_name: string; username: string; password: string }) =>
    idpHttp<IamUser>('/v1/users/', { method: 'POST', body }),
  update: (id: string, body: { display_name?: string; status?: string; password?: string }) =>
    idpHttp<IamUser>(`/v1/users/${encodeURIComponent(id)}`, { method: 'PATCH', body }),
  remove: async (id: string) => {
    const result = await idpHttp<{ deleted: boolean }>(`/v1/users/${encodeURIComponent(id)}`, { method: 'DELETE' });
    reclaimTeams(`/v1/users/${encodeURIComponent(id)}/reclaim-teams`);
    return result;
  },
  setOrgs: async (id: string, group_ids: string[]) => {
    const result = await idpHttp<{ group_ids: string[] }>(
      `/v1/users/${encodeURIComponent(id)}/orgs`,
      { method: 'PUT', body: { group_ids } },
    );
    reclaimTeams(`/v1/users/${encodeURIComponent(id)}/reclaim-teams`);
    return result;
  },
  batchCreate: (
    users: Array<{ username: string; password: string; display_name?: string; orgs?: string[] }>,
  ) =>
    idpHttp<{
      summary: { total: number; ok: number; failed: number };
      results: Array<{ row: number; username: string; ok: boolean; user_id?: string; warnings?: string[]; error?: string }>;
    }>('/v1/users/batch', { method: 'POST', body: { users } }),
};

export const A2AOutboundTemplateApi = {
  getDiscoverySettings: () =>
    http<A2ADiscoverySettings>('/v1/a2a-discovery-settings'),
  updateDiscoverySettings: (body: A2ADiscoverySettings) =>
    http<A2ADiscoverySettings>('/v1/a2a-discovery-settings', { method: 'PUT', body }),
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
  }) => http<PageResult<A2AOutboundTemplate>>('/v1/a2a-outbound-templates', { query: params }),
  getForEdit: (id: string) =>
    http<A2AOutboundTemplate & { credential?: string | null }>(
      `/v1/a2a-outbound-templates/${encodeURIComponent(id)}/edit`,
    ),
  discover: (body: { url: string; card_path?: string }) =>
    http<A2ADiscoveryCandidate>('/v1/a2a-outbound-discoveries', { method: 'POST', body }),
  create: (body: A2AOutboundTemplateCreateBody) =>
    http<A2AOutboundTemplate>('/v1/a2a-outbound-templates', { method: 'POST', body }),
  update: (id: string, body: A2AOutboundTemplateUpdateBody) =>
    http<A2AOutboundTemplate>(`/v1/a2a-outbound-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH', body,
    }),
  refresh: (id: string) =>
    http<A2AOutboundTemplate>(`/v1/a2a-outbound-templates/${encodeURIComponent(id)}:refresh`, {
      method: 'POST',
    }),
  confirmRevision: (id: string, accept: boolean) =>
    http<A2AOutboundTemplate>(
      `/v1/a2a-outbound-templates/${encodeURIComponent(id)}:confirm-revision`,
      { method: 'POST', body: { accept } },
    ),
  remove: (id: string) =>
    http<{ deleted: boolean }>(`/v1/a2a-outbound-templates/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
};

export const A2AAccessPolicyTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    mode?: 'allowlist' | 'denylist';
    search?: string;
  }) => http<PageResult<A2AAccessPolicyTemplate>>('/v1/a2a-access-policies', { query: params }),
  get: (id: string) =>
    http<A2AAccessPolicyTemplate>(`/v1/a2a-access-policies/${encodeURIComponent(id)}`),
  create: (body: A2AAccessPolicyTemplateBody) =>
    http<A2AAccessPolicyTemplate>('/v1/a2a-access-policies', { method: 'POST', body }),
  update: (id: string, body: Partial<A2AAccessPolicyTemplateBody>) =>
    http<A2AAccessPolicyTemplate>(`/v1/a2a-access-policies/${encodeURIComponent(id)}`, {
      method: 'PATCH', body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean }>(`/v1/a2a-access-policies/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
};

export const AgentTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'template_id' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<AgentTemplate>>('/v1/agent-templates/', { query: params }),
  get: (id: string) => http<AgentTemplate>(`/v1/agent-templates/${encodeURIComponent(id)}`),
  create: (body: {
    template_name: string;
    description?: string | null;
    template_ref?: Record<string, string[]>;
    enabled?: boolean;
    data?: Record<string, unknown> | null;
  }) => http<AgentTemplate>('/v1/agent-templates/', { method: 'POST', body }),
  update: (
    id: string,
    body: {
      template_name?: string;
      description?: string | null;
      template_ref?: Record<string, string[]>;
      enabled?: boolean;
      data?: Record<string, unknown> | null;
    },
  ) => http<AgentTemplate>(`/v1/agent-templates/${encodeURIComponent(id)}`, { method: 'PATCH', body }),
  remove: (id: string) =>
    http<{ deleted: boolean }>(`/v1/agent-templates/${encodeURIComponent(id)}`, { method: 'DELETE' }),
};
export const BotApi = AgentTemplateApi;

/** 实例 Agent 资源（instance_agent_resource，admin）。 */
export const InstanceAgentResourceApi = {
  listInstanceAgentResources: (
    jid: string,
    params?: {
      page?: number;
      page_size?: number;
      search?: string;
      enabled?: boolean;
      sort_by?: 'resource_id' | 'resource_name' | 'template_name' | 'granted_by' | 'expires_at' | 'enabled' | 'updated_at';
      sort_order?: 'asc' | 'desc';
    },
  ) =>
    http<PageResult<InstanceAgentResource>>(
      `/v1/instances/${encodeURIComponent(jid)}/agent-resources`,
      { query: params },
    ),
  create: (
    jid: string,
    body: {
      ref_template_id: string;
      match_exprs: MatchExpr[];
      resource_name: string;
      resource_desc?: string | null;
      /** 可选；留空由服务端自动生成 */
      resource_id?: string;
      enabled?: boolean;
      expires_at?: string | null;
    },
  ) =>
    http<{ items: InstanceAgentResource[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/agent-resources`,
      { method: 'POST', body },
    ),
  update: (
    jid: string,
    resourceId: string,
    body: {
      ref_template_id: string;
      match_exprs: MatchExpr[];
      resource_name: string;
      resource_desc?: string | null;
      enabled?: boolean;
      expires_at?: string | null;
      data?: Record<string, unknown> | null;
    },
  ) =>
    http<{ items: InstanceAgentResource[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/agent-resources/${encodeURIComponent(resourceId)}`,
      { method: 'PATCH', body },
    ),
  remove: (jid: string, resourceId: string) =>
    http<{ removed: boolean }>(
      `/v1/instances/${encodeURIComponent(jid)}/agent-resources/${encodeURIComponent(resourceId)}`,
      { method: 'DELETE' },
    ),
};

/** instance_service_resource 表一行（授权即实例化）。 */
export interface InstanceServiceResource {
  id: number;
  cluster_id: string;
  resource_id: string;
  resource_name: string;
  resource_desc: string | null;
  ref_template_id: string;
  match_expr: MatchExpr;
  priority: number;
  granted_by: string | null;
  expires_at: string | null;
  enabled: boolean;
  data: Record<string, unknown> | null;
  created_at: string | null;
  updated_at: string | null;
}
/** @deprecated 使用 InstanceServiceResource */
export type InstanceServiceResourceRecord = InstanceServiceResource;

/** 实例服务资源（instance_service_resource，admin）。 */
export const InstanceServiceResourceApi = {
  listInstanceResources: (
    jid: string,
    params?: {
      page?: number;
      page_size?: number;
      search?: string;
      enabled?: boolean;
      sort_by?:
        | 'resource_id'
        | 'resource_name'
        | 'template_name'
        | 'priority'
        | 'granted_by'
        | 'expires_at'
        | 'enabled'
        | 'updated_at';
      sort_order?: 'asc' | 'desc';
    },
  ) =>
    http<PageResult<InstanceServiceResource>>(
      `/v1/instances/${encodeURIComponent(jid)}/service-resources`,
      { query: params },
    ),
  create: (
    jid: string,
    body: {
      ref_template_id: string;
      match_exprs: MatchExpr[];
      resource_name: string;
      resource_desc?: string | null;
      /** 可选；留空由服务端自动生成 */
      resource_id?: string;
      priority?: number;
      enabled?: boolean;
      expires_at?: string | null;
    },
  ) =>
    http<{ items: InstanceServiceResource[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/service-resources`,
      { method: 'POST', body },
    ),
  update: (
    jid: string,
    resourceId: string,
    body: {
      ref_template_id: string;
      match_exprs: MatchExpr[];
      resource_name: string;
      resource_desc?: string | null;
      priority?: number;
      enabled?: boolean;
      expires_at?: string | null;
      data?: Record<string, unknown> | null;
    },
  ) =>
    http<{ items: InstanceServiceResource[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/service-resources/${encodeURIComponent(resourceId)}`,
      { method: 'PATCH', body },
    ),
  remove: (jid: string, resourceId: string) =>
    http<{ removed: boolean }>(
      `/v1/instances/${encodeURIComponent(jid)}/service-resources/${encodeURIComponent(resourceId)}`,
      { method: 'DELETE' },
    ),
};

/** 实例准入绑定 instance_grant 行。 */
export type LoginPolicy = 'allow' | 'deny';

export interface InstanceGrant {
  id: number;
  cluster_id: string;
  subject_type: 'user' | 'org' | string;
  subject_id: string;
  granted_by: string | null;
  login_policy: LoginPolicy | string;
  expires_at: string | null;
  enabled: boolean;
  data: Record<string, unknown> | null;
  created_at: string | null;
  updated_at: string | null;
}

export type InstanceBindOptions = {
  login_policy?: LoginPolicy;
  expires_at?: string | null;
  enabled?: boolean;
};

/** 实例(gateway) ↔ 用户/组织 绑定（instance_grant；全部走管理 API /api，admin）。 */
export const InstanceBindingApi = {
  // 用户 ↔ 实例
  listUsers: (jid: string) =>
    http<{ items: InstanceGrant[]; user_ids: string[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/users`,
    ),
  bindUsers: (jid: string, ids: string[], options?: InstanceBindOptions) =>
    http<{ added: string[]; skipped: string[] }>(`/v1/instances/${encodeURIComponent(jid)}/users`, {
      method: 'POST',
      body: {
        ids,
        login_policy: options?.login_policy ?? 'allow',
        expires_at: options?.expires_at ?? null,
        enabled: options?.enabled ?? true,
      },
    }),
  updateUserGrant: (
    jid: string,
    userId: string,
    body: {
      enabled?: boolean;
      login_policy?: LoginPolicy;
      expires_at?: string | null;
      clear_expires_at?: boolean;
    },
  ) =>
    http<InstanceGrant>(
      `/v1/instances/${encodeURIComponent(jid)}/users/${encodeURIComponent(userId)}`,
      { method: 'PATCH', body },
    ),
  unbindUsers: (jid: string, ids: string[]) =>
    http<{ removed: string[] }>(`/v1/instances/${encodeURIComponent(jid)}/users`, {
      method: 'DELETE',
      body: { ids },
    }),
  // 组织 ↔ 实例
  listOrgs: (jid: string) =>
    http<{ items: InstanceGrant[]; group_ids: string[] }>(
      `/v1/instances/${encodeURIComponent(jid)}/orgs`,
    ),
  bindOrgs: (jid: string, ids: string[], options?: InstanceBindOptions) =>
    http<{ added: string[]; skipped: string[] }>(`/v1/instances/${encodeURIComponent(jid)}/orgs`, {
      method: 'POST',
      body: {
        ids,
        login_policy: options?.login_policy ?? 'allow',
        expires_at: options?.expires_at ?? null,
        enabled: options?.enabled ?? true,
      },
    }),
  updateOrgGrant: (
    jid: string,
    groupId: string,
    body: {
      enabled?: boolean;
      login_policy?: LoginPolicy;
      expires_at?: string | null;
      clear_expires_at?: boolean;
    },
  ) =>
    http<InstanceGrant>(
      `/v1/instances/${encodeURIComponent(jid)}/orgs/${encodeURIComponent(groupId)}`,
      { method: 'PATCH', body },
    ),
  unbindOrgs: (jid: string, ids: string[]) =>
    http<{ removed: string[] }>(`/v1/instances/${encodeURIComponent(jid)}/orgs`, {
      method: 'DELETE',
      body: { ids },
    }),
  // 反查：一批实体各绑了哪些实例（所属实例列，防 N+1）。逗号分隔单参数,对反代最稳。
  userGateways: (userIds: string[]) =>
    http<{ bindings: Record<string, string[]> }>('/v1/user-gateways', {
      query: { user_ids: userIds.join(',') },
    }),
  orgGateways: (groupIds: string[]) =>
    http<{ bindings: Record<string, string[]> }>('/v1/org-gateways', {
      query: { group_ids: groupIds.join(',') },
    }),
  /** 删除/禁用组织前：统计 manager 侧引用（准入 / Agent 授权范围 / 配额策略） */
  orgReferences: (groupId: string) =>
    http<{
      group_id: string;
      total: number;
      instance_grants: number;
      agent_resources: number;
      service_resources: number;
      workspace_quota_policies: number;
      team_quota_policies: number;
    }>(`/v1/org-references/${encodeURIComponent(groupId)}`),
  /** 删除/禁用用户前：统计 manager 侧引用（准入 / Agent 授权范围 / 配额策略） */
  userReferences: (userId: string) =>
    http<{
      user_id: string;
      total: number;
      instance_grants: number;
      agent_resources: number;
      service_resources: number;
      workspace_quota_policies: number;
      team_quota_policies: number;
    }>(`/v1/user-references/${encodeURIComponent(userId)}`),
};

export interface UserGateway {
  cluster_id: string;
  cluster_name: string;
  gateway_status: string;
  runtime_status?: string;
  space_id?: string;
  gateway_endpoint: string | null;
}

// ---------- Instances ----------

interface InstancePageRaw {
  items: InstanceSummary[];
  total: number;
  page: number;
  page_size: number;
}

export const InstanceApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    gateway_status?: string;
    runtime_status?: string;
    search?: string;
    sort_by?:
      | 'cluster_name'
      | 'gateway_status'
      | 'runtime_status'
      | 'gateway_last_alive'
      | 'runtime_last_alive'
      | 'namespace'
      | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) =>
    http<InstancePageRaw>('/v1/instances/', { query: params }),
  /** 立即探活所有实例的 Gateway / Runtime，刷新 online/offline 状态。 */
  probeHealth: () =>
    http<{ probed: number; alive: number; dead: number; skipped: number }>(
      '/v1/instances/health-probe',
      { method: 'POST' },
    ),
  get: (id: string) => http<InstanceDetail>(`/v1/instances/${encodeURIComponent(id)}`),
  componentStatus: (id: string) =>
    http<InstanceComponentStatus>(`/v1/instances/${encodeURIComponent(id)}/component-status`),
  create: (body: CreateInstanceBody) => http<InstanceSummary>('/v1/instances/', { method: 'POST', body }),
  update: (id: string, body: UpdateInstanceBody) =>
    http<InstanceDetail>(`/v1/instances/${encodeURIComponent(id)}`, { method: 'PATCH', body }),
  remove: (id: string, force = false) =>
    http<{ deleted: boolean }>(`/v1/instances/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      query: { force },
    }),
};

export interface ImportPreflightAction {
  scope: 'manager' | 'identity' | string;
  object_type: string;
  object_id: string;
  action: 'create' | 'reuse' | 'conflict' | 'missing_dependency' | 'missing_sensitive_value' | string;
  detail: string;
}

export interface ImportPreflightReport {
  resource_type: string;
  resource_id: string;
  can_import: boolean;
  summary: Record<string, number>;
  actions: ImportPreflightAction[];
  confirmation_token: string;
}

async function workbookRequest<T>(
  path: string,
  file: File,
  retried = false,
): Promise<T> {
  const url = resolveRequestUrl(API_BASE, path, '');
  const headers: Record<string, string> = {
    'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    ...requestLanguageHeaders(),
  };
  if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
  let response = await fetch(url, { method: 'POST', headers, body: file });
  if (response.status === 401 && accessToken && !retried && await tryRefresh()) {
    return workbookRequest<T>(path, file, true);
  }
  const text = await response.text();
  let json: unknown = null;
  if (text) {
    try { json = JSON.parse(text); } catch { /* handled below */ }
  }
  if (!response.ok) {
    const detail = json && typeof json === 'object' && 'detail' in json
      ? (json as { detail: unknown }).detail
      : response.statusText;
    throw new ApiError(response.status, formatApiErrorDetail(detail), json);
  }
  const wrapped = json as ResponseModel<T>;
  if (!wrapped || wrapped.code !== 200) {
    throw new ApiError(response.status, wrapped?.message || 'unknown error', json);
  }
  return wrapped.data as T;
}

async function workbookExportRequest(
  resourceType: string,
  resourceIds: string[],
  retried = false,
): Promise<{ blob: Blob; filename: string }> {
  const path = `/v1/import-export/${encodeURIComponent(resourceType)}/export`;
  const url = resolveRequestUrl(API_BASE, path, '');
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...requestLanguageHeaders(),
  };
  if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
  let response = await fetch(url, {
    method: 'POST',
    headers,
    body: JSON.stringify({ resource_ids: resourceIds }),
  });
  if (response.status === 401 && accessToken && !retried && await tryRefresh()) {
    return workbookExportRequest(resourceType, resourceIds, true);
  }
  if (!response.ok) {
    const text = await response.text();
    let detail: unknown = response.statusText;
    try { detail = (JSON.parse(text) as { detail?: unknown }).detail ?? detail; } catch { /* noop */ }
    throw new ApiError(response.status, formatApiErrorDetail(detail));
  }
  const disposition = response.headers.get('Content-Disposition') || '';
  const fallback = `${resourceType}-${resourceIds.length === 1 ? resourceIds[0] : 'selection'}.xlsx`;
  const filename = disposition.match(/filename="?([^";]+)"?/i)?.[1] || fallback;
  return { blob: await response.blob(), filename };
}

export const ImportExportApi = {
  exportResources: (resourceType: string, resourceIds: string[]) =>
    workbookExportRequest(resourceType, resourceIds),
  preflight: (resourceType: string, file: File) =>
    workbookRequest<ImportPreflightReport>(
      `/v1/import-export/${encodeURIComponent(resourceType)}/preflight`,
      file,
    ),
  import: (resourceType: string, file: File, confirmationToken: string) =>
    workbookRequest<{
      resource_type: string;
      resource_id: string;
      created_manager_objects: number;
      created_identity_objects: Array<{ object_type: string; object_id: string }>;
      reused_objects: number;
      pending_sync: string[];
    }>(
      `/v1/import-export/${encodeURIComponent(resourceType)}/import?confirmation_token=${encodeURIComponent(confirmationToken)}`,
      file,
    ),
  exportCluster: async (id: string): Promise<{ blob: Blob; filename: string }> => {
    const path = `/v1/import-export/cluster/${encodeURIComponent(id)}/export`;
    const url = resolveRequestUrl(API_BASE, path, '');
    const headers: Record<string, string> = {};
    if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
    let response = await fetch(url, { headers });
    if (response.status === 401 && accessToken && await tryRefresh()) {
      if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
      response = await fetch(url, { headers });
    }
    if (!response.ok) {
      const text = await response.text();
      let detail: unknown = response.statusText;
      try { detail = (JSON.parse(text) as { detail?: unknown }).detail ?? detail; } catch { /* noop */ }
      throw new ApiError(response.status, formatApiErrorDetail(detail));
    }
    const disposition = response.headers.get('Content-Disposition') || '';
    const filename = disposition.match(/filename="?([^";]+)"?/i)?.[1] || `cluster-${id}.xlsx`;
    return { blob: await response.blob(), filename };
  },
  preflightCluster: (file: File) =>
    workbookRequest<ImportPreflightReport>('/v1/import-export/cluster/preflight', file),
  importCluster: (file: File, confirmationToken: string) =>
    workbookRequest<{
      resource_type: string;
      resource_id: string;
      created_manager_objects: number;
      created_identity_objects: Array<{ object_type: string; object_id: string }>;
      reused_objects: number;
      pending_sync: string[];
    }>(`/v1/import-export/cluster/import?confirmation_token=${encodeURIComponent(confirmationToken)}`, file),
};

// ---------- Deployments ----------

/** 管理面启动部署（/v1/deployments，admin 子树：产品面 up + 幂等重跑升级）。 */
export const DeploymentApi = {
  /** 本 Manager 所在命名空间（环境变量 NAMESPACE），供新建集群向导预填。 */
  getManagerNamespace: () =>
    http<{ namespace: string | null }>('/v1/deployments/manager-namespace'),
  /** 默认部署参数（密码掩码）+ 工具版本 + 可用性。 */
  getDefaults: () => http<DeploymentDefaults>('/v1/deployments/defaults'),
  /** 更新默认部署参数（白名单键；值为 "******" 的键服务端忽略）。 */
  updateDefaults: (body: { env: Record<string, string> }) =>
    http<{ env: Record<string, string> }>('/v1/deployments/defaults', {
      method: 'PUT',
      body,
    }),
  /** 创建部署任务；400 校验 / 409 同命名空间活跃任务 / 503 功能不可用（detail 中文）。 */
  create: (body: CreateDeploymentBody) =>
    http<DeploymentCreateResult>('/v1/deployments/', { method: 'POST', body }),
  list: (params?: {
    page?: number;
    page_size?: number;
    status?: string;
    namespace?: string;
    /** 按任务 ID / 命名空间 / 实例名 / 状态模糊搜索 */
    search?: string;
  }) => http<PageResult<DeploymentTaskSummary>>('/v1/deployments/', { query: params }),
  get: (id: string) =>
    http<DeploymentTaskDetail>(`/v1/deployments/${encodeURIComponent(id)}`),
  /** 增量拉取任务日志（after_seq 游标）。 */
  listLogs: (id: string, afterSeq = 0, limit = 500) =>
    http<DeploymentLogChunk>(`/v1/deployments/${encodeURIComponent(id)}/logs`, {
      query: { after_seq: afterSeq, limit },
    }),
  /** 取消任务（running → 请求标记；终态冲突 409）。 */
  cancel: (id: string) =>
    http<{ deployment_id: string; status: string }>(
      `/v1/deployments/${encodeURIComponent(id)}/cancel`,
      { method: 'POST' },
    ),
};

// ---------- Templates ----------

export type ModelTemplateConnectionTestResult = {
  ok: boolean;
  latency_ms: number;
  status_code?: number | null;
  checked_url: string;
  model_id_found?: boolean | null;
  detail?: string | null;
  /** 失败分类：timeout / network / auth / balance / rate_limit / not_found / model_not_found / target_blocked / redirect / server / http_error / unknown */
  error_code?: string | null;
};

export type ModelTemplateConnectionTestBody = {
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  timeout?: number;
  verify_ssl?: boolean;
  data?: Record<string, unknown> | null;
};

export const ModelTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    model_type?: string;
    model_provider?: string;
    search?: string;
    sort_by?:
      | 'template_name'
      | 'description'
      | 'model_provider'
      | 'model_id'
      | 'model_type'
      | 'api_base'
      | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) =>
    http<PageResult<ModelTemplate>>('/v1/model-templates', { query: params }),
  get: (id: string) => http<ModelTemplate>(`/v1/model-templates/${encodeURIComponent(id)}`),
  create: (body: ModelTemplateCreateBody) =>
    http<ModelTemplate>('/v1/model-templates', { method: 'POST', body }),
  update: (id: string, body: ModelTemplateUpdateBody) =>
    http<ModelTemplate>(`/v1/model-templates/${encodeURIComponent(id)}`, { method: 'PATCH', body }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(`/v1/model-templates/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
  testConnection: (id: string) =>
    http<ModelTemplateConnectionTestResult>(
      `/v1/model-templates/${encodeURIComponent(id)}/test-connection`,
      { method: 'POST' },
    ),
  testConnectionDraft: (body: ModelTemplateConnectionTestBody) =>
    http<ModelTemplateConnectionTestResult>('/v1/model-templates/test-connection', {
      method: 'POST',
      body,
    }),
};

export const EmbeddingTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    model_provider?: string;
    search?: string;
    sort_by?:
      | 'template_name'
      | 'description'
      | 'model_provider'
      | 'model_id'
      | 'api_base'
      | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<EmbeddingTemplate>>('/v1/embedding-templates', { query: params }),
  get: (id: string) =>
    http<EmbeddingTemplate>(`/v1/embedding-templates/${encodeURIComponent(id)}`),
  create: (body: EmbeddingTemplateCreateBody) =>
    http<EmbeddingTemplate>('/v1/embedding-templates', { method: 'POST', body }),
  update: (id: string, body: EmbeddingTemplateUpdateBody) =>
    http<EmbeddingTemplate>(`/v1/embedding-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/embedding-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
};

export const ExtensionTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    component?: string;
    hook_type?: string;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'component' | 'hook_type' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ExtensionConfigTemplate>>('/v1/extension-config-templates', { query: params }),
  get: (id: string) =>
    http<ExtensionConfigTemplate>(`/v1/extension-config-templates/${encodeURIComponent(id)}`),
  create: (body: ExtensionConfigTemplateCreateBody) =>
    http<ExtensionConfigTemplate>('/v1/extension-config-templates', { method: 'POST', body }),
  update: (id: string, body: ExtensionConfigTemplateUpdateBody) =>
    http<ExtensionConfigTemplate>(`/v1/extension-config-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/extension-config-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const ExpertPackageTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ExpertPackageTemplate>>('/v1/expert-package-templates', { query: params }),
  get: (id: string) =>
    http<ExpertPackageTemplate>(`/v1/expert-package-templates/${encodeURIComponent(id)}`),
  create: (body: ExpertPackageTemplateCreateBody) =>
    http<ExpertPackageTemplate>('/v1/expert-package-templates', { method: 'POST', body }),
  update: (id: string, body: ExpertPackageTemplateUpdateBody) =>
    http<ExpertPackageTemplate>(`/v1/expert-package-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/expert-package-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
};

export const SkillPrebuiltTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    skill_id?: string;
    package_url?: string;
    source_id?: string;
    search?: string;
    sort_by?:
      | 'template_name'
      | 'description'
      | 'package_url'
      | 'skill_id'
      | 'source_id'
      | 'version_id'
      | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<SkillPrebuiltTemplate>>('/v1/skill-prebuilt-templates', { query: params }),
  get: (id: string) =>
    http<SkillPrebuiltTemplate>(`/v1/skill-prebuilt-templates/${encodeURIComponent(id)}`),
  create: (body: SkillPrebuiltTemplateCreateBody) =>
    http<SkillPrebuiltTemplate>('/v1/skill-prebuilt-templates', { method: 'POST', body }),
  update: (id: string, body: SkillPrebuiltTemplateUpdateBody) =>
    http<SkillPrebuiltTemplate>(`/v1/skill-prebuilt-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/skill-prebuilt-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const McpTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<McpTemplate>>('/v1/mcp-templates', { query: params }),
  get: (id: string) => http<McpTemplate>(`/v1/mcp-templates/${encodeURIComponent(id)}`),
  create: (body: McpTemplateCreateBody) =>
    http<McpTemplate>('/v1/mcp-templates', { method: 'POST', body }),
  update: (id: string, body: McpTemplateUpdateBody) =>
    http<McpTemplate>(`/v1/mcp-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/mcp-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
};

export const SourceConfigTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    kind?: string;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'kind' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<SourceConfigTemplate>>('/v1/source-config-templates', { query: params }),
  get: (id: string) =>
    http<SourceConfigTemplate>(`/v1/source-config-templates/${encodeURIComponent(id)}`),
  create: (body: SourceConfigTemplateCreateBody) =>
    http<SourceConfigTemplate>('/v1/source-config-templates', { method: 'POST', body }),
  update: (id: string, body: SourceConfigTemplateUpdateBody) =>
    http<SourceConfigTemplate>(`/v1/source-config-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/source-config-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' },
    ),
};

export const ExecutionGuardTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ExecutionGuardTemplate>>('/v1/execution-guard-templates', { query: params }),
  get: (id: string) =>
    http<ExecutionGuardTemplate>(`/v1/execution-guard-templates/${encodeURIComponent(id)}`),
  create: (body: ExecutionGuardTemplateCreateBody) =>
    http<ExecutionGuardTemplate>('/v1/execution-guard-templates', { method: 'POST', body }),
  update: (id: string, body: ExecutionGuardTemplateUpdateBody) =>
    http<ExecutionGuardTemplate>(`/v1/execution-guard-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/execution-guard-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const A2uiTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<A2uiTemplate>>('/v1/a2ui-templates', { query: params }),
  get: (id: string) =>
    http<A2uiTemplate>(`/v1/a2ui-templates/${encodeURIComponent(id)}`),
  create: (body: A2uiTemplateCreateBody) =>
    http<A2uiTemplate>('/v1/a2ui-templates', { method: 'POST', body }),
  update: (id: string, body: A2uiTemplateUpdateBody) =>
    http<A2uiTemplate>(`/v1/a2ui-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/a2ui-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const RecommendationTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<RecommendationTemplate>>('/v1/recommendation-templates', { query: params }),
  get: (id: string) =>
    http<RecommendationTemplate>(`/v1/recommendation-templates/${encodeURIComponent(id)}`),
  create: (body: RecommendationTemplateCreateBody) =>
    http<RecommendationTemplate>('/v1/recommendation-templates', { method: 'POST', body }),
  update: (id: string, body: RecommendationTemplateUpdateBody) =>
    http<RecommendationTemplate>(`/v1/recommendation-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/recommendation-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const AdvancedConfigTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<AdvancedConfigTemplate>>('/v1/advanced-config-templates', { query: params }),
  get: (id: string) =>
    http<AdvancedConfigTemplate>(`/v1/advanced-config-templates/${encodeURIComponent(id)}`),
  create: (body: AdvancedConfigTemplateCreateBody) =>
    http<AdvancedConfigTemplate>('/v1/advanced-config-templates', { method: 'POST', body }),
  update: (id: string, body: AdvancedConfigTemplateUpdateBody) =>
    http<AdvancedConfigTemplate>(`/v1/advanced-config-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/advanced-config-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const PermissionsTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<PermissionsTemplate>>('/v1/permissions-templates', { query: params }),
  get: (id: string) =>
    http<PermissionsTemplate>(`/v1/permissions-templates/${encodeURIComponent(id)}`),
  create: (body: PermissionsTemplateCreateBody) =>
    http<PermissionsTemplate>('/v1/permissions-templates', { method: 'POST', body }),
  update: (id: string, body: PermissionsTemplateUpdateBody) =>
    http<PermissionsTemplate>(`/v1/permissions-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/permissions-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const ReactTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ReactTemplate>>('/v1/react-templates', { query: params }),
  get: (id: string) =>
    http<ReactTemplate>(`/v1/react-templates/${encodeURIComponent(id)}`),
  create: (body: ReactTemplateCreateBody) =>
    http<ReactTemplate>('/v1/react-templates', { method: 'POST', body }),
  update: (id: string, body: ReactTemplateUpdateBody) =>
    http<ReactTemplate>(`/v1/react-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/react-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const ServiceConfigTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'description' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ServiceConfigTemplate>>('/v1/service-config-templates', { query: params }),
  get: (id: string) =>
    http<ServiceConfigTemplate>(`/v1/service-config-templates/${encodeURIComponent(id)}`),
  create: (body: ServiceConfigTemplateCreateBody) =>
    http<ServiceConfigTemplate>('/v1/service-config-templates', { method: 'POST', body }),
  importTemplates: (templates: ServiceConfigTemplateCreateBody[]) =>
    http<ServiceConfigTemplate[]>('/v1/service-config-templates/import', {
      method: 'POST',
      body: { templates },
    }),
  update: (id: string, body: ServiceConfigTemplateUpdateBody) =>
    http<ServiceConfigTemplate>(`/v1/service-config-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/service-config-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

export const ContainerTemplateApi = {
  list: (params?: {
    page?: number;
    page_size?: number;
    enabled?: boolean;
    search?: string;
    sort_by?: 'template_name' | 'container_id' | 'updated_at';
    sort_order?: 'asc' | 'desc';
  }) => http<PageResult<ContainerTemplate>>('/v1/container-templates', { query: params }),
  get: (id: string) =>
    http<ContainerTemplate>(`/v1/container-templates/${encodeURIComponent(id)}`),
  create: (body: ContainerTemplateCreateBody) =>
    http<ContainerTemplate>('/v1/container-templates', { method: 'POST', body }),
  update: (id: string, body: ContainerTemplateUpdateBody) =>
    http<ContainerTemplate>(`/v1/container-templates/${encodeURIComponent(id)}`, {
      method: 'PATCH',
      body,
    }),
  remove: (id: string) =>
    http<{ deleted: boolean; template_id: string }>(
      `/v1/container-templates/${encodeURIComponent(id)}`,
      { method: 'DELETE' }
    ),
};

// ---------- Application Config (per-instance) ----------

function instanceBase(instanceId: string) {
  return `/v1/instances/${encodeURIComponent(instanceId)}`;
}

export const LogMaskingRuleApi = {
  list: (
    instanceId: string,
    params?: {
      enabled?: boolean;
      source?: string;
      search?: string;
      sort_by?: 'rule_name' | 'description' | 'pattern' | 'replacement' | 'priority' | 'updated_at';
      sort_order?: 'asc' | 'desc';
    }
  ) =>
    http<ListItemsResult<LogMaskingRule>>(`${instanceBase(instanceId)}/log-masking-rules`, {
      query: params,
    }),
  get: (instanceId: string, ruleId: string) =>
    http<LogMaskingRule>(
      `${instanceBase(instanceId)}/log-masking-rules/${encodeURIComponent(ruleId)}`
    ),
  create: (instanceId: string, body: LogMaskingRuleCreateBody) =>
    http<LogMaskingRule>(`${instanceBase(instanceId)}/log-masking-rules`, { method: 'POST', body }),
  update: (instanceId: string, ruleId: string, body: LogMaskingRuleUpdateBody) =>
    http<LogMaskingRule>(
      `${instanceBase(instanceId)}/log-masking-rules/${encodeURIComponent(ruleId)}`,
      { method: 'PATCH', body }
    ),
  remove: (instanceId: string, ruleId: string) =>
    http<void>(`${instanceBase(instanceId)}/log-masking-rules/${encodeURIComponent(ruleId)}`, {
      method: 'DELETE',
    }),
};

export const LoggingApi = {
  get: (instanceId: string) => http<LoggingConfig>(`${instanceBase(instanceId)}/logging`),
  upsert: (instanceId: string, body: LoggingConfigUpsertBody) =>
    http<LoggingConfig>(`${instanceBase(instanceId)}/logging`, { method: 'PUT', body }),
  remove: (instanceId: string) =>
    http<void>(`${instanceBase(instanceId)}/logging`, { method: 'DELETE' }),
};

export const ContentMaskingApi = {
  get: (instanceId: string) =>
    http<ContentMaskingConfig>(`${instanceBase(instanceId)}/content-masking`),
  upsert: (instanceId: string, body: ContentMaskingConfigUpsertBody) =>
    http<ContentMaskingConfig>(`${instanceBase(instanceId)}/content-masking`, {
      method: 'PUT',
      body,
    }),
  remove: (instanceId: string) =>
    http<void>(`${instanceBase(instanceId)}/content-masking`, { method: 'DELETE' }),
};

export const CronPolicyApi = {
  get: (instanceId: string) => http<CronPolicy>(`${instanceBase(instanceId)}/cron-policy`),
  upsert: (instanceId: string, body: CronPolicyUpsertBody) =>
    http<CronPolicy>(`${instanceBase(instanceId)}/cron-policy`, { method: 'PUT', body }),
  remove: (instanceId: string) =>
    http<void>(`${instanceBase(instanceId)}/cron-policy`, { method: 'DELETE' }),
};

export const UserPreferenceDefaultApi = {
  get: (instanceId: string) =>
    http<UserPreferenceDefault>(`${instanceBase(instanceId)}/user-preference-default`),
  upsert: (instanceId: string, body: UserPreferenceDefaultUpsertBody) =>
    http<UserPreferenceDefault>(`${instanceBase(instanceId)}/user-preference-default`, {
      method: 'PUT',
      body,
    }),
};

export const ModelResponseLanguageDefaultApi = {
  get: (instanceId: string) =>
    http<ModelResponseLanguageDefault>(`${instanceBase(instanceId)}/model-response-language-default`),
  upsert: (instanceId: string, body: ModelResponseLanguageDefaultUpsertBody) =>
    http<ModelResponseLanguageDefault>(`${instanceBase(instanceId)}/model-response-language-default`, {
      method: 'PUT',
      body,
    }),
};

export const PackageCatalogApi = {
  catalog: () => http<PackageCatalog>('/v1/package-catalog'),
};

export const WorkspaceQuotaApi = {
  list: (
    instanceId: string,
    params?: {
      policy_id?: string;
      enabled?: boolean;
      search?: string;
      sort_by?:
        | 'policy_name'
        | 'policy_desc'
        | 'priority'
        | 'match_expr'
        | 'limit_bytes'
        | 'soft_percent'
        | 'hard_percent'
        | 'source'
        | 'source_order_num'
        | 'updated_at';
      sort_order?: 'asc' | 'desc';
      page?: number;
      page_size?: number;
    },
  ) =>
    http<PageResult<WorkspaceQuotaPolicy>>(
      `${instanceBase(instanceId)}/workspace-quota/policies`,
      { query: params },
    ),
  listUsage: (
    instanceId: string,
    params?: {
      user_id?: string;
      group_id?: string;
      bot_id?: string;
      search?: string;
      status?: WorkspaceQuotaUsageStatus;
      page?: number;
      page_size?: number;
    },
  ) =>
    http<WorkspaceQuotaUsageListResult>(
      `${instanceBase(instanceId)}/workspace-quota/usage`,
      { query: params },
    ),
  create: (instanceId: string, body: WorkspaceQuotaPolicyCreateBody) =>
    http<WorkspaceQuotaPolicy>(`${instanceBase(instanceId)}/workspace-quota/policies`, {
      method: 'POST',
      body,
    }),
  update: (instanceId: string, policyId: string, body: WorkspaceQuotaPolicyPatchBody) =>
    http<WorkspaceQuotaPolicy>(
      `${instanceBase(instanceId)}/workspace-quota/policies/${encodeURIComponent(policyId)}`,
      { method: 'PATCH', body },
    ),
  remove: (instanceId: string, policyId: string) =>
    http<void>(
      `${instanceBase(instanceId)}/workspace-quota/policies/${encodeURIComponent(policyId)}`,
      { method: 'DELETE' },
    ),
};

export const TeamQuotaApi = {
  list: (instanceId: string) =>
    http<TeamQuotaPolicyListResult>(`${instanceBase(instanceId)}/team-quota/policies`),
  upsert: (instanceId: string, body: TeamQuotaPolicyUpsertBody) =>
    http<TeamQuotaPolicy>(`${instanceBase(instanceId)}/team-quota/policy`, {
      method: 'PUT',
      body,
    }),
  remove: (instanceId: string, policyId: string) =>
    http<void>(
      `${instanceBase(instanceId)}/team-quota/policies/${encodeURIComponent(policyId)}`,
      { method: 'DELETE' },
    ),
  listUsage: (instanceId: string) =>
    http<TeamQuotaUsageListResult>(`${instanceBase(instanceId)}/team-quota/usage`),
};

export const TeamSwarmflowApi = {
  list: (instanceId: string) =>
    http<TeamSwarmflowPolicyListResult>(
      `${instanceBase(instanceId)}/team-swarmflow/policies`
    ),
  upsert: (instanceId: string, body: TeamSwarmflowPolicyUpsertBody) =>
    http<TeamSwarmflowPolicy>(`${instanceBase(instanceId)}/team-swarmflow/policy`, {
      method: 'PUT',
      body,
    }),
  remove: (instanceId: string, policyId: string) =>
    http<void>(
      `${instanceBase(instanceId)}/team-swarmflow/policies/${encodeURIComponent(policyId)}`,
      { method: 'DELETE' },
    ),
};

export const AuditLogApi = {
  get: (instanceId: string) => http<AuditLogConfig>(`${instanceBase(instanceId)}/audit-log`),
  upsert: (instanceId: string, body: AuditLogConfigUpsertBody) =>
    http<AuditLogConfig>(`${instanceBase(instanceId)}/audit-log`, { method: 'PUT', body }),
  remove: (instanceId: string) =>
    http<void>(`${instanceBase(instanceId)}/audit-log`, { method: 'DELETE' }),
};
