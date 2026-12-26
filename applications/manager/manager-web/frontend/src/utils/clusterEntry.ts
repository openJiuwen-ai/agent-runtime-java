import type { InstanceDetail } from '../types';
import { allComponentsConnected } from './overview';

export type ClusterEntryMethod = 'connect' | 'deploy';

export function clusterEntryState(instance: InstanceDetail) {
  const raw = instance.data?.manager_setup;
  const saved = raw && typeof raw === 'object' && !Array.isArray(raw)
    ? raw as Record<string, unknown> : {};
  const deploymentId = typeof instance.data?.deployment_id === 'string' ? instance.data.deployment_id : '';
  const verified = saved.connection_verified === true;
  const managed = Boolean(deploymentId || saved.method === 'connect' || saved.method === 'deploy');
  const method: ClusterEntryMethod = deploymentId || saved.method === 'deploy' ? 'deploy' : 'connect';
  // Successful probes leave timestamps even if the service goes offline before the lock is saved.
  const previouslyConnected = Boolean(instance.gateway_last_alive && instance.runtime_last_alive);
  return {
    method,
    deploymentId,
    verified,
    needsVerification: managed && !verified,
    locked: method === 'deploy' || verified || (managed && (previouslyConnected || allComponentsConnected(instance))),
  };
}

/** A saved task ID replaces the creation screen, including after reload or Back. */
export function clusterDeploymentWizardPath(deploymentId: string, context = new URLSearchParams()) {
  const query = new URLSearchParams({ deployment: deploymentId });
  const template = context.get('template') || context.get('templateId');
  if (template) query.set('template', template);
  const returnTo = context.get('returnTo');
  if (returnTo) query.set('returnTo', returnTo);
  return '/configuration-wizard?' + query;
}
