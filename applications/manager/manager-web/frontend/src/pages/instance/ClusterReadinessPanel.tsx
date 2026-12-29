import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { StatusBadge } from '../../components/StatusBadge';
import { ApiError, InstanceApi } from '../../services/api';
import type { ClusterSetupProgress } from '../../utils/clusterSetupProgress';

export function ClusterReadinessPanel({ data, refreshing, reload }: {
  data: ClusterSetupProgress;
  refreshing: boolean;
  reload: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const [probing, setProbing] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [highlight, setHighlight] = useState(false);

  useEffect(() => {
    if (!highlight) return;
    const timer = window.setTimeout(() => setHighlight(false), 2400);
    return () => window.clearTimeout(timer);
  }, [highlight]);

  async function checkConnections() {
    if (probing) return;
    setProbing(true); setError(''); setMessage(''); setHighlight(false);
    try {
      const result = await InstanceApi.probeHealth();
      await reload();
      setMessage(t('redesign.workbench.readinessProbeDone', {
        probed: result.probed,
        alive: result.alive,
        dead: result.dead,
      }));
      setHighlight(true);
    } catch (cause) {
      setError(cause instanceof ApiError ? cause.detail : String(cause));
    } finally { setProbing(false); }
  }

  return <aside className="card cluster-readiness" aria-label={t('redesign.workbench.readinessTitle')}>
    <div className="card-header"><h2>{t('redesign.workbench.readinessTitle')}</h2><button className="btn sm" title={t('redesign.workbench.readinessCheckTitle')} disabled={probing || refreshing} onClick={() => void checkConnections()}>{probing ? t('redesign.workbench.readinessChecking') : t('redesign.workbench.readinessCheckConnections')}</button></div>
    <div className={'cluster-readiness__section' + (highlight ? ' is-highlighted' : '')}>
      <strong className="text-sm">{t('redesign.workbench.readinessComponentConnectivity')}</strong>
      <div className="cluster-readiness__connections" aria-label={t('redesign.workbench.readinessComponentConnectivity')}>{([['Gateway', data.instance.gateway_status], ['Runtime', data.instance.runtime_status]] as const).map(([label, status]) => <div key={label} title={`${label}: ${status || 'pending'}`} aria-label={`${label}: ${status || 'pending'}`}><span className="text-xs text-muted">{label}</span><StatusBadge status={status || 'pending'} /></div>)}</div>
      {message && <p className="cluster-readiness__message text-xs text-muted" role="status">{message}</p>}
      {error && <p className="cluster-readiness__message text-xs text-danger" role="alert">{error}</p>}
    </div>
    <div className="cluster-readiness__section">
      <strong className="text-sm">{t('redesign.workbench.readinessUserConsoleTitle')}</strong>
      <p className="text-xs text-muted mt-2">{t('redesign.workbench.readinessUserConsoleHint')}</p>
    </div>
  </aside>;
}
