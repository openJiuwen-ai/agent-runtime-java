export type ModelTypeValue = string[];

export interface ModelTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  model_type: ModelTypeValue;
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  parameters?: Record<string, unknown> | null;
  timeout: number;
  retry_count: number;
  verify_ssl: boolean;
  enabled: boolean;
  /** 只读：在 Agent 配置模板各模型槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ModelTemplateCreateBody {
  template_name: string;
  description?: string | null;
  model_type: ModelTypeValue;
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  parameters?: Record<string, unknown> | null;
  timeout?: number;
  verify_ssl?: boolean;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type ModelTemplateUpdateBody = Partial<ModelTemplateCreateBody>;

export interface EmbeddingTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  parameters?: Record<string, unknown> | null;
  client_config?: Record<string, unknown> | null;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 embedding_model 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface EmbeddingTemplateCreateBody {
  template_name: string;
  description?: string | null;
  api_base: string;
  api_key: string;
  model_id: string;
  model_provider: string;
  parameters?: Record<string, unknown>;
  client_config?: Record<string, unknown>;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type EmbeddingTemplateUpdateBody = Partial<EmbeddingTemplateCreateBody>;

/** 与设计文档 hook_config 字段说明一致 */
export interface HookConfig {
  handler: string;
  params?: Record<string, unknown>;
  schedule?: string;
  data?: Record<string, unknown>;
}

export interface ExtensionConfigTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  component: string;
  hook_type: string;
  hook_config: HookConfig;
  custom_config?: Record<string, unknown> | null;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 extension_config 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ExtensionConfigTemplateCreateBody {
  template_name: string;
  description?: string | null;
  component: string;
  hook_type: string;
  hook_config: HookConfig;
  custom_config?: Record<string, unknown>;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type ExtensionConfigTemplateUpdateBody = Partial<ExtensionConfigTemplateCreateBody>;

export type ExpertPackageKind = 'agent_template' | 'agent_group';

export interface ExpertPackageItem {
  kind: ExpertPackageKind;
  asset_id: string;
  version: string;
}

export interface ExpertPackageTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  packages: ExpertPackageItem[];
  enabled: boolean;
  revision: number;
  reference_count: number;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ExpertPackageTemplateCreateBody {
  template_name: string;
  description?: string | null;
  packages: ExpertPackageItem[];
  enabled?: boolean;
}

export type ExpertPackageTemplateUpdateBody = Partial<{
  template_name: string;
  description: string | null;
  packages: ExpertPackageItem[];
  enabled: boolean;
  /** 打开编辑时的 revision；与服务端不一致时返回 409 */
  expected_revision: number;
}>;

export interface SkillPrebuiltTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  skill_id: string;
  package_url?: string | null;
  source_id?: string | null;
  version_id?: string | null;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 skill_prebuilt 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface SkillPrebuiltTemplateCreateBody {
  template_name: string;
  description?: string | null;
  skill_id: string;
  package_url?: string;
  source_id?: string;
  version_id?: string;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type SkillPrebuiltTemplateUpdateBody = Partial<
  Omit<SkillPrebuiltTemplateCreateBody, 'package_url' | 'data'>
> & {
  package_url?: string | null;
  data?: Record<string, unknown> | null;
};

/** 远程 MCP 连接配置（管理面 MVP 不暴露 stdio）。 */
export type McpRemoteTransport = 'sse' | 'streamable-http' | 'http';

export interface McpEntry {
  name: string;
  transport: McpRemoteTransport | string;
  url: string;
  headers?: Record<string, string> | null;
  auth_headers?: Record<string, string> | null;
  timeout_s?: number | null;
  [key: string]: unknown;
}

export interface McpTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  mcp_entry: McpEntry;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 mcp 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface McpTemplateCreateBody {
  template_name: string;
  description?: string | null;
  mcp_entry: McpEntry;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type McpTemplateUpdateBody = Partial<McpTemplateCreateBody>;

export interface PermissionsTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 permissions 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  body: Record<string, unknown>;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface PermissionsTemplateCreateBody {
  template_name: string;
  description?: string | null;
  enabled?: boolean;
  body: Record<string, unknown>;
  data?: Record<string, unknown>;
}

export type PermissionsTemplateUpdateBody = Partial<PermissionsTemplateCreateBody>;

export type SourceConfigKind = 'skill' | 'connector' | 'plugin';

export interface SourceConfigTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  kind: SourceConfigKind | string;
  source_entry: Record<string, unknown>;
  enabled: boolean;
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface SourceConfigTemplateCreateBody {
  template_name: string;
  description?: string | null;
  kind: SourceConfigKind | string;
  source_entry: Record<string, unknown>;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type SourceConfigTemplateUpdateBody = Partial<SourceConfigTemplateCreateBody>;

export interface ExecutionGuardTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  /** 只读：在 Agent 配置模板 execution_guard 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  body: Record<string, unknown>;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}


export interface ExecutionGuardTemplateCreateBody {
  template_name: string;
  description?: string | null;
  enabled?: boolean;
  body: Record<string, unknown>;
  data?: Record<string, unknown>;
}

export type ExecutionGuardTemplateUpdateBody = Partial<ExecutionGuardTemplateCreateBody>;

export interface AdvancedConfigTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  progressive_tool_enabled: boolean;
  progressive_tool_optimize: boolean;
  a4p_enabled: boolean;
  enable_kv_cache_affinity: boolean;
  /** 只读：在 Agent 配置模板 advanced_config 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface AdvancedConfigTemplateCreateBody {
  template_name: string;
  description?: string | null;
  enabled?: boolean;
  progressive_tool_enabled?: boolean;
  progressive_tool_optimize?: boolean;
  a4p_enabled?: boolean;
  enable_kv_cache_affinity?: boolean;
  data?: Record<string, unknown>;
}

export type AdvancedConfigTemplateUpdateBody = Partial<AdvancedConfigTemplateCreateBody>;

export interface A2uiTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  /** 界面功能开关，对应运行时 config.a2ui.enabled。配方本身是否启用看 enabled。 */
  a2ui_enabled: boolean;
  protocol_version: string;
  stream_validation_enabled: boolean;
  dev_smoke_tools_enabled: boolean;
  /** 只读：在 Agent 配置模板 a2ui 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface A2uiTemplateCreateBody {
  template_name: string;
  description?: string | null;
  enabled?: boolean;
  a2ui_enabled?: boolean;
  protocol_version?: string;
  stream_validation_enabled?: boolean;
  dev_smoke_tools_enabled?: boolean;
  data?: Record<string, unknown> | null;
}

export type A2uiTemplateUpdateBody = Partial<A2uiTemplateCreateBody>;

export interface RecommendationTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  topic_enabled: boolean;
  prompt_enabled: boolean;
  /** 对话模型模板 ID（model_template.template_id），不含密钥 */
  model: string;
  /** 只读：在 Agent 配置模板 recommendation 槽位引用本模板的 Agent 配置模板数 */
  reference_count: number;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface RecommendationTemplateCreateBody {
  template_name: string;
  description?: string | null;
  enabled?: boolean;
  topic_enabled?: boolean;
  prompt_enabled?: boolean;
  model?: string;
  data?: Record<string, unknown> | null;
}

export type RecommendationTemplateUpdateBody = Partial<RecommendationTemplateCreateBody>;

/** React 运行策略模板（企业版 config.yaml::react 段上移管理面）。 */
export interface ReactTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  enabled: boolean;
  /** 只读：在 Agent 模板 react 槽位引用本模板的 Agent 模板数 */
  reference_count: number;
  body: Record<string, unknown>;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ReactTemplateCreateBody {
  template_name: string;
  description?: string;
  enabled?: boolean;
  body: Record<string, unknown>;
  data?: Record<string, unknown>;
}

export type ReactTemplateUpdateBody = Partial<ReactTemplateCreateBody>;

export interface ServiceConfigTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  namespace: string;
  node_name?: string | null;
  fs_group?: number | null;
  pod_name: string;
  sse_path: string;
  kubeconfig?: string | null;
  ready_timeout: number;
  ready_poll_interval: number;
  main_container_id?: string | null;
  sidecar_container_ids?: string[] | null;
  /** initContainer 装配标记：sidecar_container_ids 的有序子集（列表序 = 启动顺序） */
  init_sidecar_container_ids?: string[] | null;
  volumes?: Record<string, unknown>[] | null;
  pod_labels?: Record<string, string> | null;
  /** 只读：绑定的容器模板摘要（main 在前，仅含可解析的绑定） */
  bound_containers?: ServiceConfigContainerBrief[] | null;
  /** 只读：从绑定容器派生的主容器镜像 */
  main_image?: string | null;
  min_idle_pods: number;
  pod_concurrency: number;
  pod_ttl: number;
  message_timeout: number;
  scope_concurrency: number;
  session_ttl: number;
  periodic_refresh_enabled?: boolean;
  periodic_refresh_times?: string[] | null;
  periodic_refresh_timezone?: string;
  enabled: boolean;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ServiceConfigTemplateCreateBody {
  template_name: string;
  description?: string | null;
  namespace?: string;
  node_name?: string | null;
  fs_group?: number | null;
  pod_name?: string;
  sse_path?: string;
  kubeconfig?: string | null;
  ready_timeout?: number;
  ready_poll_interval?: number;
  main_container_id?: string;
  sidecar_container_ids?: string[];
  /** null = 清空全部 initContainer 标记（与模板行 null 对齐） */
  init_sidecar_container_ids?: string[] | null;
  volumes?: Record<string, unknown>[];
  pod_labels?: Record<string, string>;
  min_idle_pods?: number;
  pod_concurrency?: number;
  pod_ttl?: number;
  message_timeout?: number;
  scope_concurrency?: number;
  session_ttl?: number;
  periodic_refresh_enabled?: boolean;
  periodic_refresh_times?: string[];
  periodic_refresh_timezone?: string;
  enabled?: boolean;
  data?: Record<string, unknown>;
}

export type ServiceConfigTemplateUpdateBody = Partial<ServiceConfigTemplateCreateBody>;

/** k8s per-container restartPolicy：仅 initContainer 形态装配时生效（普通容器跟随 pod 级） */
export type ContainerRestartPolicy = 'Always' | 'OnFailure' | 'Never';

export interface A2AOutboundTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  source_url: string;
  card_path: string;
  agent_card: Record<string, unknown>;
  card_fingerprint: string;
  card_revision: number;
  selected_interface: Record<string, unknown>;
  credential_configured: boolean;
  connect_timeout_seconds: number;
  sync_wait_seconds: number;
  enabled: boolean;
  /** 只读：生效出站集合覆盖本模板的 Agent 配置模板数 */
  reference_count: number;
  pending_revision?: Record<string, unknown> | null;
  last_checked_at?: string | null;
  last_error_code?: string | null;
  last_error_summary?: string | null;
  updated_at?: string | null;
}

export interface A2ADiscoveryCandidate {
  discovery_id: string;
  expires_at: string;
  source_url: string;
  card_path: string;
  card_url: string;
  card_fingerprint: string;
  agent_card: Record<string, unknown>;
  selected_interface: Record<string, unknown>;
}

export interface A2ADiscoverySettings {
  allow_http: boolean;
  allow_private_network: boolean;
  allow_public_http: boolean;
}

export interface A2AOutboundTemplateCreateBody {
  discovery_id: string;
  template_name: string;
  description?: string | null;
  credential?: string;
  connect_timeout_seconds?: number;
  sync_wait_seconds?: number;
  enabled?: boolean;
}

export interface A2AOutboundTemplateUpdateBody {
  template_name?: string;
  description?: string | null;
  credential?: string;
  clear_credential?: boolean;
  connect_timeout_seconds?: number;
  sync_wait_seconds?: number;
  enabled?: boolean;
}

export type A2AAccessPolicyMode = 'allowlist' | 'denylist';

export interface A2AAccessPolicyTemplate {
  id: number;
  policy_id: string;
  policy_name: string;
  description?: string | null;
  mode: A2AAccessPolicyMode;
  member_template_ids: string[];
  enabled: boolean;
  revision: number;
  reference_count: number;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface A2AAccessPolicyTemplateBody {
  policy_name: string;
  description?: string | null;
  mode: A2AAccessPolicyMode;
  member_template_ids: string[];
  enabled?: boolean;
}

/** 容器规格（service_config_container），供运行时模板引用。 */
export interface ServiceConfigContainer {
  id: number;
  container_id: string;
  name: string;
  image: string;
  image_pull_policy: string;
  ports?: unknown[] | null;
  env?: unknown[] | null;
  env_from?: unknown[] | null;
  resources?: Record<string, unknown> | null;
  volume_mounts?: unknown[] | null;
  security_context?: Record<string, unknown> | null;
  readiness_probe?: Record<string, unknown> | null;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

/** 容器模板（service_config_container 的独立维护视图），业务主键 template_id。 */
export interface ContainerTemplate {
  id: number;
  template_id: string;
  template_name: string;
  description?: string | null;
  container_id: string;
  name: string;
  image: string;
  image_pull_policy: string;
  ports?: unknown[] | null;
  env?: unknown[] | null;
  env_from?: unknown[] | null;
  resources?: Record<string, unknown> | null;
  volume_mounts?: unknown[] | null;
  security_context?: Record<string, unknown> | null;
  readiness_probe?: Record<string, unknown> | null;
  command?: string[] | null;
  args?: string[] | null;
  /** 仅 initContainer 形态装配时渲染生效（普通容器跟随 pod 级 restartPolicy） */
  restart_policy?: ContainerRestartPolicy | null;
  /** 只读：引用该容器模板的运行时模板数量 */
  reference_count: number;
  enabled: boolean;
  data?: Record<string, unknown> | null;
  created_at?: string | null;
  updated_at?: string | null;
}

export interface ContainerTemplateCreateBody {
  template_name: string;
  description?: string | null;
  container_id: string;
  name?: string;
  image?: string;
  image_pull_policy?: string;
  ports?: unknown[] | null;
  env?: unknown[] | null;
  env_from?: unknown[] | null;
  resources?: Record<string, unknown> | null;
  volume_mounts?: unknown[] | null;
  security_context?: Record<string, unknown> | null;
  readiness_probe?: Record<string, unknown> | null;
  command?: string[] | null;
  args?: string[] | null;
  restart_policy?: ContainerRestartPolicy | null;
  enabled?: boolean;
  data?: Record<string, unknown> | null;
}

export type ContainerTemplateUpdateBody = Partial<ContainerTemplateCreateBody>;

/** 运行时模板 Out 中携带的绑定容器摘要。 */
export interface ServiceConfigContainerBrief {
  container_id: string;
  template_id: string;
  template_name: string;
  image: string;
}
