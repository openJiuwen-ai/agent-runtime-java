import type { InstanceAgentResource, InstanceServiceResource } from '../services/api';
import { isActiveConfiguration } from './clusterSetupProgress';
import { matchExprToEditorString } from './matchExpr';

/** An explicit template handoff starts a new binding when that template is not bound yet. */
export function initialWizardResource<T extends InstanceServiceResource | InstanceAgentResource>(resources: T[], templateId?: string): T | undefined {
  if (templateId) return resources.find(row => row.ref_template_id === templateId);
  return resources.find(row => isActiveConfiguration(row)) ?? resources.find(row => row.enabled) ?? resources[0];
}

export function runtimePriorityConflict(resources: InstanceServiceResource[], priority: number, editingId?: string): boolean {
  return resources.some(row => row.resource_id !== editingId && row.enabled && row.priority === priority);
}

/** On retry after a partially successful request, reuse only this attempt's exact binding. */
export function matchingAttemptResource<T extends InstanceServiceResource | InstanceAgentResource>(
  resources: T[], attempt: { templateId: string; name: string; scope: string; priority?: number; enabled: boolean; expiresAt: string | null },
): T | undefined {
  return resources.find(row => row.ref_template_id === attempt.templateId && row.resource_name === attempt.name
    && matchExprToEditorString(row.match_expr) === attempt.scope
    && row.enabled === attempt.enabled && ((!row.expires_at && !attempt.expiresAt)
      || Boolean(row.expires_at && attempt.expiresAt && Date.parse(row.expires_at) === Date.parse(attempt.expiresAt)))
    && (attempt.priority === undefined || ('priority' in row && row.priority === attempt.priority)));
}
