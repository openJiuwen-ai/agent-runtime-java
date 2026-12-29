import { collectPages } from '../utils/overview';
import {
  EmbeddingTemplateApi,
  ExtensionTemplateApi,
  McpTemplateApi,
  ModelTemplateApi,
  ExecutionGuardTemplateApi,
  AdvancedConfigTemplateApi,
  A2uiTemplateApi,
  RecommendationTemplateApi,
  PermissionsTemplateApi,
  ReactTemplateApi,
  A2AAccessPolicyTemplateApi,
  ExpertPackageTemplateApi,
  SkillPrebuiltTemplateApi,
  SourceConfigTemplateApi,
} from './api';
export interface TemplateOption {
  template_id: string;
  label: string;
  /** Already-bound plugin sources stay visible but cannot be newly selected. */
  readOnly?: boolean;
}

export async function loadTemplateOptions(): Promise<Record<string, TemplateOption[]>> {
  const [models, embeddings, skills, extensions, mcps, sourceConfigs, permissions, executionGuards, advancedConfigs, a2uiTemplates, recommendationTemplates, reacts, a2aPolicies, expertPackages] = await Promise.all([
    collectPages((page, page_size) => ModelTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => EmbeddingTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => SkillPrebuiltTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => ExtensionTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => McpTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => SourceConfigTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => PermissionsTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => ExecutionGuardTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => AdvancedConfigTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => A2uiTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => RecommendationTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => ReactTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => A2AAccessPolicyTemplateApi.list({ page, page_size, enabled: true })),
    collectPages((page, page_size) => ExpertPackageTemplateApi.list({ page, page_size, enabled: true })),
  ]);

  const toOpt = (id: string, name: string): TemplateOption => ({
    template_id: id,
    label: name ? `${name} (${id})` : id,
  });

  const modelOptions = models.map((m) => toOpt(m.template_id, m.template_name));
  const bySlot: Record<string, TemplateOption[]> = {};
  for (const slot of [
    'default_model',
    'video_model',
    'audio_model',
    'vision_model',
    'image_gen_model',
  ] as const) {
    bySlot[slot] = modelOptions;
  }

  bySlot.embedding_model = embeddings.map((t) =>
    toOpt(t.template_id, t.template_name),
  );
  bySlot.skill_prebuilt = skills.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.extension_config = extensions.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.mcp = mcps.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.source_config = sourceConfigs.map((t) => ({
    ...toOpt(
      t.template_id,
      t.kind === 'skill' ? t.template_name : `${t.template_name} · ${t.kind}`,
    ),
    // 技能源、连接器源可新选。已绑定的插件源仍在列表中，保存时不会被丢掉。
    ...(t.kind === 'plugin' ? { readOnly: true } : {}),
  }));
  bySlot.permissions = permissions.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.execution_guard = executionGuards.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.advanced_config = advancedConfigs.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.a2ui = a2uiTemplates.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.recommendation = recommendationTemplates.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.react = reacts.map((t) => toOpt(t.template_id, t.template_name));
  bySlot.a2a_access_policy = a2aPolicies.map((t) =>
    toOpt(t.policy_id, `${t.policy_name} · ${t.mode}`),
  );
  bySlot.expert_package = expertPackages.map((t) => toOpt(t.template_id, t.template_name));
  return bySlot;
}
