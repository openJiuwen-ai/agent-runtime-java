import { useTranslation } from 'react-i18next';
import type { InstanceSummary } from '../../types';
import { useAsync } from '../../hooks/useAsync';
import { useRouter } from '../../router';
import { loadClusterBindings, type ClusterSetupCatalog } from '../../services/clusterSetup';
import { completedClusterSetupStages, deriveClusterSetupProgress, verifyClusterSetupProgress } from '../../utils/clusterSetupProgress';
import { allComponentsConnected } from '../../utils/overview';
import { ClusterManagementActions } from '../../components/ClusterManagementActions';
import { WarnBadge, type WarnBadgeLink } from '../../components/WarnBadge';
import { ClusterCardStats } from './ClusterCardStats';

export function ClusterCard({ instance, catalog, revision, onChanged }: {
  instance: InstanceSummary;
  catalog: { data: ClusterSetupCatalog | null; loading: boolean; error: string | null; reload: () => Promise<void> };
  revision: string;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const { navigate } = useRouter();
  const id = instance.cluster_id;
  const bindings = useAsync(() => loadClusterBindings(id), [id, revision]);
  const progress = bindings.data ? catalog.data
    ? verifyClusterSetupProgress({ instance, ...bindings.data, ...catalog.data })
    : deriveClusterSetupProgress({ instance, ...bindings.data }) : null;
  const loading = bindings.loading || catalog.loading;
  const error = bindings.error || catalog.error;
  const connected = allComponentsConnected(instance);
  const setupComplete = !loading && !error && catalog.data && progress && completedClusterSetupStages(progress)[5];
  const links: WarnBadgeLink[] = [];
  if (!loading && !error && progress) {
    const missing = (labelKey: string, to: string, openTarget: WarnBadgeLink['openTarget']) => links.push({ label: t('guide.missingItem', { item: t(labelKey) }), to: `/instances/${encodeURIComponent(id)}/${to}`, openTarget });
    if (!progress.admission.total) {
      missing('instanceDetail.accessPanel.instance.users', 'access', 'accessUsers');
      missing('instanceDetail.accessPanel.instance.orgs', 'access', 'accessOrgs');
    }
    if (!progress.agents.total) missing('instanceDetail.resourcePanel.tabs.agent', 'agent-resources', 'agentResourceAdd');
    if (!progress.runtime.total) missing('instanceDetail.resourcePanel.tabs.serviceResource', 'service-resources', 'serviceResourceAdd');
  }
  const stats = {
    data: progress ? { agents: progress.agents.total, admission: progress.admission.total, runtimes: progress.runtime.total } : null,
    loading,
    error,
    reload: async () => { await Promise.all([bindings.reload(), catalog.reload()]); },
  };
  return <article className="card cluster-card">
    <div className="cluster-card__head">
      <div className="cluster-card__identity min-w-0">
        <div className="cluster-card__identity-icon" aria-hidden="true">⌁</div>
        <div className="min-w-0"><div className="flex items-center gap-2"><h2 className="truncate text-base font-semibold">{instance.cluster_name}</h2></div><p className="mono mt-1 truncate text-xs text-muted">{id} · {instance.namespace || 'default'}</p></div>
      </div>
      <div className="ml-auto flex shrink-0 items-center gap-2">
        {links.length > 0 && <WarnBadge className="opacity-100" links={links} />}
        {setupComplete ? <span className="pill sm ok">{t('redesign.connected')}</span> : !connected && <span className="pill sm warn">{t('redesign.inspect')}</span>}
      </div>
    </div>
    <ClusterCardStats stats={stats} />
    {!connected && <div className="cluster-card__notice"><span className="statusDot" />{t('redesign.clusterNeedsInspection')}</div>}
    <div className="cluster-card__actions">
      <button type="button" className="btn" onClick={() => navigate(`/instances/${encodeURIComponent(id)}/cluster-config`)}>{t('redesign.clusterWorkbench')}</button>
      {!loading && !setupComplete && (
        <button type="button" className="btn primary" onClick={() => navigate(`/instances/${encodeURIComponent(id)}/setup`)}>
          {t('redesign.continueClusterSetup')}
        </button>
      )}
      <div className="cluster-card__management-actions"><ClusterManagementActions compact size="md" instanceId={id} name={instance.cluster_name} namespace={instance.namespace} onDeleted={onChanged} /></div>
    </div>
  </article>;
}
