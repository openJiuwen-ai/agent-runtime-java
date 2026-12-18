import { useTranslation } from 'react-i18next';

/** Counts saved active bindings, independently of component connectivity. */
export function ClusterCardStats({ stats }: { stats: {
  data: { agents: number; admission: number; runtimes: number } | null;
  loading: boolean;
  error: string | null;
  reload: () => Promise<void>;
} }) {
  const { t } = useTranslation();
  const items = [
    { key: 'admission' as const, label: t('redesign.cardStats.admission'), hint: t('redesign.cardStats.admissionHint') },
    { key: 'agents' as const, label: t('redesign.cardStats.agents'), hint: t('redesign.cardStats.agentsHint') },
    { key: 'runtimes' as const, label: t('redesign.cardStats.runtimes'), hint: t('redesign.cardStats.runtimesHint') },
  ];

  return (
    <div>
      <div className="cluster-card__stats" aria-busy={stats.loading}>
        {items.map((item) => (
          <div key={item.key} title={item.hint}>
            <span>{item.label}</span>
            <strong>{stats.loading ? '…' : stats.data?.[item.key] ?? '—'}</strong>
          </div>
        ))}
      </div>
      {stats.error && (
        <div className="flex items-center justify-between gap-2 mt-2 text-xs">
          <span className="text-danger" role="alert" title={stats.error}>{t('redesign.cardStats.loadFailed')}</span>
          <button type="button" className="btn sm" onClick={() => void stats.reload()}>{t('redesign.cardStats.retry')}</button>
        </div>
      )}
    </div>
  );
}
