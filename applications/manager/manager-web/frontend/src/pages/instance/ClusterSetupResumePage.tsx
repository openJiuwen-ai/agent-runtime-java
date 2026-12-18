import { useEffect } from 'react';
import { useTranslation } from 'react-i18next';
import { useClusterSetupProgress } from '../../hooks/useClusterSetupProgress';
import { useRouter } from '../../router';
import { clusterPagePath } from '../../utils/clusterNavigation';
import { guidedClusterResumeStage, guidedClusterWizardPath } from '../../utils/clusterWizard';

/** Resume from saved server configuration rather than wizard URLs or browser history. */
export function ClusterSetupResumePage({ instanceId }: { instanceId: string }) {
  const state = useClusterSetupProgress(instanceId);
  const { navigate, params } = useRouter();
  const { t } = useTranslation();
  useEffect(() => {
    if (!state.loading && state.data) navigate(guidedClusterWizardPath(instanceId, guidedClusterResumeStage(state.data.nextSection), params), { replace: true });
  }, [state.loading, state.data, instanceId, params, navigate]);
  if (state.error) return <div className="card" role="alert"><p className="text-danger">{state.error}</p><div className="flex gap-2 mt-3"><button className="btn" onClick={() => void state.reload()}>{t('redesign.workbench.resumeRetry')}</button><button className="btn" onClick={() => navigate(clusterPagePath(instanceId, 'cluster-config', params))}>{t('redesign.workbench.returnToWorkbench')}</button></div></div>;
  return <div className="card" role="status">{t('redesign.workbench.resuming')}</div>;
}
