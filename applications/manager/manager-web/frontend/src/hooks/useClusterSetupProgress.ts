import { useAsync } from './useAsync';
import { useGuideStore } from '../stores/guideStore';
import { useRouter } from '../router';
import { loadClusterSetupProgress } from '../services/clusterSetup';

export function useClusterSetupProgress(instanceId: string, localRevision = 0) {
  const revision = useGuideStore(state => state.revision);
  const { path } = useRouter();
  const state = useAsync(() => loadClusterSetupProgress(instanceId), [instanceId, revision, path, localRevision]);
  // Never render another cluster's cached data while a new request is loading.
  return { ...state, data: state.data?.instance.cluster_id === instanceId ? state.data : null };
}
