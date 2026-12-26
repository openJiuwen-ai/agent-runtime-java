import { InstanceApi } from './api';
import { clusterEntryState, type ClusterEntryMethod } from '../utils/clusterEntry';
import { allComponentsConnected } from '../utils/overview';

/** Persist the completed entry while preserving existing deployment and extension data. */
export async function completeClusterEntry(instanceId: string, method: ClusterEntryMethod) {
  const instance = await InstanceApi.get(instanceId);
  if (!allComponentsConnected(instance)) throw new Error('Gateway / Runtime connection is not ready.');
  const entry = clusterEntryState(instance);
  if (entry.verified) return instance;
  const previous = instance.data?.manager_setup;
  return InstanceApi.update(instanceId, { data: {
    ...instance.data,
    manager_setup: {
      ...(previous && typeof previous === 'object' && !Array.isArray(previous) ? previous : {}),
      method, connection_verified: true,
    },
  } });
}
