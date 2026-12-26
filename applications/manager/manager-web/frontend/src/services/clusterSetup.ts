import { AgentTemplateApi, InstanceAgentResourceApi, InstanceApi, InstanceBindingApi, InstanceServiceResourceApi, ServiceConfigTemplateApi } from './api';
import { collectPages } from '../utils/overview';
import { verifyClusterSetupProgress } from '../utils/clusterSetupProgress';

export async function loadClusterSetupCatalog() {
  const [agentTemplates, runtimeTemplates] = await Promise.all([
    collectPages((page, page_size) => AgentTemplateApi.list({ page, page_size })),
    collectPages((page, page_size) => ServiceConfigTemplateApi.list({ page, page_size })),
  ]);
  return { agentTemplates, runtimeTemplates };
}

export async function loadClusterBindings(instanceId: string) {
  const [users, orgs, agents, runtimes] = await Promise.all([
    InstanceBindingApi.listUsers(instanceId), InstanceBindingApi.listOrgs(instanceId),
    collectPages((page, page_size) => InstanceAgentResourceApi.listInstanceAgentResources(instanceId, { page, page_size, enabled: true })),
    collectPages((page, page_size) => InstanceServiceResourceApi.listInstanceResources(instanceId, { page, page_size, enabled: true })),
  ]);
  return { users: users.items, orgs: orgs.items, agents, runtimes };
}

/** Shared saved-state check for the wizard, cluster cards and configuration workspace. */
export async function loadClusterSetupProgress(instanceId: string) {
  const [instance, bindings, catalog] = await Promise.all([
    InstanceApi.get(instanceId), loadClusterBindings(instanceId), loadClusterSetupCatalog(),
  ]);
  return verifyClusterSetupProgress({ instance, ...bindings, ...catalog });
}

export type ClusterSetupCatalog = Awaited<ReturnType<typeof loadClusterSetupCatalog>>;
