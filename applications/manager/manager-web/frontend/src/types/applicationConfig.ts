export interface LogMaskingRule {
  id: number;
  cluster_id: string;
  rule_id: string;
  rule_name: string;
  description?: string | null;
  pattern: string;
  replacement: string;
  priority: number;
  with_fingerprint: boolean;
  source: string;
  enabled: boolean;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface LogMaskingRuleCreateBody {
  rule_name: string;
  description?: string | null;
  pattern: string;
  replacement?: string;
  priority?: number;
  with_fingerprint?: boolean;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type LogMaskingRuleUpdateBody = Partial<LogMaskingRuleCreateBody>;

export type PermissionAction = 'allow' | 'ask' | 'deny';
export type PermissionMode = 'normal' | 'strict';
export type PermissionSeverity = 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL';

export interface PermissionToolEntry {
  key: string;
  name: string;
  action: PermissionAction;
}

/** 与 config.yaml permissions.rules[*] 对齐 */
export interface PermissionRuleEntry {
  key: string;
  id: string;
  tools: string[];
  pattern: string;
  severity: PermissionSeverity;
}

export interface PermissionsFormState {
  enabled: boolean;
  /** 技能加载时是否根据 SKILL.md 权限声明触发动态授权 */
  skillAuthorizationEnabled: boolean;
  schema: string;
  permissionMode: PermissionMode;
  /** config.yaml defaults，如 { '*': 'allow' } */
  defaults: Record<string, PermissionAction>;
  tools: PermissionToolEntry[];
  rules: PermissionRuleEntry[];
  ownerScopes: Record<string, unknown>;
  denyGuidanceMessage: string;
  externalDirectory?: Record<string, unknown>;
  /** 整块 file_guard JSON，与 config.yaml 字段一致 */
  fileGuardJson: string;
}

export type WorkspaceQuotaMatchExpr = string | string[] | null;

export interface WorkspaceQuotaPolicy {
  policy_id: string;
  cluster_id: string;
  policy_name: string;
  policy_desc?: string | null;
  match_expr: WorkspaceQuotaMatchExpr;
  priority: number;
  limit_bytes: number;
  soft_percent: number;
  hard_percent: number;
  /** manual：管理员手写；approval：扩容审批写入 */
  source?: 'manual' | 'approval' | string;
  source_order_num?: string | null;
  /** 审批来源策略：管理面不可改核心字段，仅可停用/删除 */
  locked?: boolean;
  enabled: boolean;
  created_at?: string | null;
  created_by?: string | null;
  updated_at?: string | null;
  updated_by?: string | null;
}

export interface WorkspaceQuotaPolicyCreateBody {
  policy_name: string;
  policy_desc?: string | null;
  match_expr?: WorkspaceQuotaMatchExpr;
  priority?: number;
  limit_bytes: number;
  soft_percent?: number;
  hard_percent?: number;
}

export interface WorkspaceQuotaPolicyPatchBody {
  policy_name?: string;
  policy_desc?: string | null;
  limit_bytes?: number;
  match_expr?: WorkspaceQuotaMatchExpr;
  priority?: number;
  soft_percent?: number;
  hard_percent?: number;
  enabled?: boolean;
}

export type WorkspaceQuotaUsageStatus = 'ok' | 'warn' | 'block';

export interface WorkspaceQuotaUsage {
  cluster_id: string;
  user_id: string;
  group_id: string;
  bot_id: string;
  used_bytes: number;
  limit_bytes: number;
  source_policy_id: string;
  status: WorkspaceQuotaUsageStatus;
  reported_at?: string | null;
}

export interface WorkspaceQuotaUsageSummary {
  subject_count: number;
  total_used_bytes: number;
  ok_count: number;
  warn_count: number;
  block_count: number;
  top_items: Array<
    Pick<
      WorkspaceQuotaUsage,
      'user_id' | 'group_id' | 'bot_id' | 'used_bytes' | 'limit_bytes' | 'status'
    >
  >;
}

export interface WorkspaceQuotaUsageListResult {
  items: WorkspaceQuotaUsage[];
  total: number;
  page: number;
  page_size: number;
  summary: WorkspaceQuotaUsageSummary;
}

export interface TeamQuotaPolicy {
  cluster_id: string;
  policy_id: string;
  policy_name: string;
  policy_desc?: string | null;
  match_expr: WorkspaceQuotaMatchExpr;
  priority: number;
  max_teams_per_user: number;
  max_teammates_per_team: number;
  max_teams_per_org: number;
  source?: string;
  enabled: boolean;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface TeamQuotaPolicyUpsertBody {
  policy_id?: string | null;
  policy_name?: string;
  policy_desc?: string | null;
  match_expr?: WorkspaceQuotaMatchExpr;
  priority?: number;
  max_teams_per_user: number;
  max_teammates_per_team: number;
  max_teams_per_org?: number;
  enabled?: boolean;
}

export interface TeamQuotaTeamUsage {
  team_id: string;
  used: number;
  limit: number;
}

export interface TeamQuotaUsage {
  user_id: string;
  group_id: string;
  bot_id: string;
  used: number;
  limit: number;
  default: number;
  teams: TeamQuotaTeamUsage[];
}

export interface TeamQuotaOrgUsage {
  group_id: string;
  used: number;
  limit: number;
}

export interface TeamQuotaUsageListResult {
  items: TeamQuotaUsage[];
  count: number;
  orgs?: TeamQuotaOrgUsage[];
}

export interface TeamQuotaPolicyListResult {
  items: TeamQuotaPolicy[];
  total: number;
}

export interface TeamSwarmflowPayload {
  allowed: boolean;
  default_enabled: boolean;
  max_workflows: number;
  agents_per_run?: number | null;
  max_agents_total?: number | null;
  swarmflow_budget?: number | null;
}

export interface TeamSwarmflowPolicy {
  cluster_id: string;
  policy_id: string;
  policy_name: string;
  policy_desc?: string | null;
  match_expr: WorkspaceQuotaMatchExpr;
  priority: number;
  swarmflow: TeamSwarmflowPayload | null;
  source?: string;
  enabled: boolean;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface TeamSwarmflowPolicyUpsertBody {
  policy_id?: string | null;
  policy_name?: string;
  policy_desc?: string | null;
  match_expr?: WorkspaceQuotaMatchExpr;
  priority?: number;
  swarmflow: TeamSwarmflowPayload | null;
  enabled?: boolean;
}

export interface TeamSwarmflowPolicyListResult {
  items: TeamSwarmflowPolicy[];
  total: number;
}

export interface ListItemsResult<T> {
  items: T[];
}

export type LogLevel = 'DEBUG' | 'INFO' | 'WARNING' | 'ERROR' | 'CRITICAL' | 'NOTSET';

export interface LoggingConfig {
  id?: number;
  cluster_id: string;
  level: LogLevel;
  console_level?: LogLevel | null;
  gateway?: LogLevel | null;
  channel?: LogLevel | null;
  agent_server?: LogLevel | null;
  full?: LogLevel | null;
  harness?: LogLevel | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface LoggingConfigUpsertBody {
  level: LogLevel;
  console_level?: LogLevel | null;
  gateway?: LogLevel | null;
  channel?: LogLevel | null;
  agent_server?: LogLevel | null;
  full?: LogLevel | null;
  harness?: LogLevel | null;
}

/** 网页出站内容脱敏规则：与 Gateway content_masking_config.rules 同构 */
export interface ContentMaskingRule {
  title: string;
  pattern: string;
}

export interface ContentMaskingConfig {
  id?: number;
  cluster_id: string;
  enabled: boolean;
  rules: ContentMaskingRule[];
  source?: string;
  revision?: number;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ContentMaskingConfigUpsertBody {
  enabled: boolean;
  rules: ContentMaskingRule[];
}

export interface CronPolicy {
  id?: number;
  cluster_id: string;
  max_jobs_per_user: number;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface CronPolicyUpsertBody {
  max_jobs_per_user: number;
}

export type PreferredLanguage = 'zh' | 'en';
export type ModelResponseLanguage = 'auto' | 'zh' | 'en';

export interface UserPreferenceDefault {
  id?: number;
  cluster_id: string;
  preferred_language: PreferredLanguage;
  extras?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface UserPreferenceDefaultUpsertBody {
  preferred_language: PreferredLanguage;
  /** 未传则不覆盖服务端已有 extras。 */
  extras?: Record<string, unknown> | null;
}

export interface ModelResponseLanguageDefault {
  id?: number;
  cluster_id: string;
  model_response_language: ModelResponseLanguage;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ModelResponseLanguageDefaultUpsertBody {
  model_response_language: ModelResponseLanguage;
}

export interface PackageCatalogItem {
  kind: 'agent_template' | 'agent_group';
  id: string;
  display_name: string;
  version: string;
  description?: string;
}

export interface PackageCatalog {
  items: PackageCatalogItem[];
  error?: string;
}

export type AuditOtelProtocol = 'grpc' | 'http';

export interface AuditLogFormatSpec {
  schema_version: string;
  header_fields: string[];
  content_fields: string[];
  required_fields: string[];
  placeholder: string;
  timestamp_format: string;
}

export interface AuditLogOtelConfig {
  enabled: boolean;
  endpoint: string;
  protocol: AuditOtelProtocol;
  headers: Record<string, string>;
}

/** PUT body（与 AuditLogUpsertRequest 对齐；不含 service / ntp） */
export interface AuditLogConfigUpsertBody {
  format: AuditLogFormatSpec;
  otel?: AuditLogOtelConfig;
  data_center?: string | null;
  system_code?: string | null;
  node?: string | null;
}

/** GET data（扁平列 + 权威 body） */
export interface AuditLogConfig {
  id?: number;
  cluster_id: string;
  schema_version?: string;
  otel_enabled?: boolean;
  otel_endpoint?: string | null;
  otel_protocol?: string;
  data_center?: string;
  system_code?: string;
  node?: string | null;
  body?: {
    format?: AuditLogFormatSpec;
    otel?: Partial<AuditLogOtelConfig> & { headers?: Record<string, string> };
    data_center?: string;
    system_code?: string;
    node?: string | null;
  } | null;
  source?: string;
  revision?: number;
  created_at?: string | null;
  updated_at?: string | null;
}
