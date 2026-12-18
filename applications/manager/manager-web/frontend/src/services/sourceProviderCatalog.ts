import type { SourceConfigKind } from '../types';

/**
 * Manager-side catalogue of product source providers.
 *
 * Live registration lives on Agent/Gateway ExtensionRegistry
 * (`register_*_source_extension`). Manager cannot query that at template-edit
 * time, so this list mirrors the built-in extensions shipped with the product.
 * Keep in sync with:
 * - jiuwenswarm/extensions/swarm_connector_hub (openjiuwen-hub)
 * - jiuwenswarm/extensions/swarm_skill_hub (swarmskillhub)
 */
export interface SourceProviderOption {
  provider_type: string;
  /** i18n key under sourceConfigTemplate.* */
  labelKey: string;
  default_source_id: string;
  /** Declared Provider capabilities (checkbox options + defaults). */
  capabilities: string[];
  /** Plaza tab label default (options.display_name). */
  default_display_name?: string;
  default_endpoint_ref?: string;
  /** download_policy.allowed_hosts defaults (required for install/download). */
  default_allowed_hosts: string[];
}

const CONNECTOR_PROVIDERS: SourceProviderOption[] = [
  {
    provider_type: 'openjiuwen-hub',
    labelKey: 'sourceConfigTemplate.provider_openjiuwen_hub',
    default_source_id: 'openjiuwen-hub',
    default_display_name: 'OpenJiuwen Hub',
    capabilities: ['search', 'get_artifact', 'get_detail', 'check_updates'],
    default_endpoint_ref: 'https://swarmskills.openjiuwen.com',
    default_allowed_hosts: [
      'swarmskills.openjiuwen.com',
      'openjiuwen-market.obs.*.myhuaweicloud.com',
    ],
  },
];

const SKILL_PROVIDERS: SourceProviderOption[] = [
  {
    provider_type: 'swarmskillhub',
    labelKey: 'sourceConfigTemplate.provider_swarmskillhub',
    default_source_id: 'swarmskillhub',
    default_display_name: 'SwarmSkillHub',
    capabilities: ['search', 'check_updates', 'get_artifact'],
    default_endpoint_ref: 'https://swarmskills.openjiuwen.com',
    default_allowed_hosts: [
      'swarmskills.openjiuwen.com',
      'openjiuwen-market.obs.*.myhuaweicloud.com',
    ],
  },
];

export function providersForKind(kind: SourceConfigKind): SourceProviderOption[] {
  if (kind === 'connector') return CONNECTOR_PROVIDERS;
  if (kind === 'skill') return SKILL_PROVIDERS;
  return [];
}

export function findProvider(
  kind: SourceConfigKind,
  providerType: string,
): SourceProviderOption | undefined {
  const key = providerType.trim();
  return providersForKind(kind).find((p) => p.provider_type === key);
}

export function parseCapabilityList(raw: string): string[] {
  return raw
    .split(/[,\n]/)
    .map((item) => item.trim())
    .filter(Boolean);
}

export function joinCapabilityList(items: string[]): string {
  return items.join(', ');
}
