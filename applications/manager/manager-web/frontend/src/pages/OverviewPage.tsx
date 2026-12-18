import { collectPages, allComponentsConnected } from '../utils/overview';
import { useTranslation } from 'react-i18next';
import { InstanceApi, SystemApi } from '../services/api';
import { useAsync } from '../hooks/useAsync';
import { useRouter } from '../router';
import { StatusBadge } from '../components/StatusBadge';
import { WorkspaceNote } from '../components/WorkspaceNote';
import './OverviewPage.css';

export const loadOverviewInstances = () => collectPages((page, page_size) => InstanceApi.list({ page, page_size }));

function MetricIcon({ tone }: { tone: 'api' | 'instances' | 'healthy' | 'attention' }) {
  return (
    <span className={`overview-metric__icon overview-metric__icon--${tone}`} aria-hidden="true">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        {tone === 'api' && (
          <>
            <circle cx="12" cy="12" r="3" />
            <path d="M12 3v2.5M12 18.5V21M3 12h2.5M18.5 12H21M5.6 5.6l1.8 1.8M16.6 16.6l1.8 1.8M18.4 5.6l-1.8 1.8M7.4 16.6l-1.8 1.8" />
          </>
        )}
        {tone === 'instances' && (
          <>
            <rect x="3" y="5" width="18" height="6" rx="1.5" />
            <rect x="3" y="13" width="18" height="6" rx="1.5" />
            <path d="M7 16h2M11 16h2" />
          </>
        )}
        {tone === 'healthy' && (
          <>
            <circle cx="12" cy="12" r="9" />
            <path d="m8.5 12.5 2.2 2.2 4.8-5" />
          </>
        )}
        {tone === 'attention' && (
          <>
            <path d="M10.3 4.3 2.8 17.1A2 2 0 0 0 4.5 20h15a2 2 0 0 0 1.7-2.9L13.7 4.3a2 2 0 0 0-3.4 0Z" />
            <path d="M12 9v4M12 17h.01" />
          </>
        )}
      </svg>
    </span>
  );
}

export function OverviewPage() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const tr = (cn: string, en: string) => zh ? cn : en;
  const { navigate } = useRouter();
  const instances = useAsync(loadOverviewInstances, []);
  const health = useAsync(() => SystemApi.health(), []);
  const rows = instances.data || [];
  const healthy = rows.filter(allComponentsConnected);
  const attention = rows.filter(r => !healthy.includes(r));

  const apiStatus = health.loading
    ? '…'
    : health.error
      ? tr('连接失败', 'Unavailable')
      : health.data?.status === 'ok'
        ? tr('连接正常', 'Connected')
        : tr('状态未知', 'Unknown');
  const apiTone = health.error ? 'attention' : health.data?.status === 'ok' ? 'healthy' : 'api';

  return (
    <div className="workspace-overview workspace-overview--home">
      <section className="overview-hero" aria-labelledby="overview-hero-title">
        <div className="overview-hero__glow" aria-hidden="true" />
        <div className="overview-hero__grid" aria-hidden="true" />
        <div className="overview-hero__copy">
          <p className="overview-hero__eyebrow">{tr('统一管理平台', 'Unified management')}</p>
          <h1 id="overview-hero-title" className="page-title overview-hero__title">
            {tr('管理总览', 'Management overview')}
          </h1>
          <p className="page-subtitle overview-hero__subtitle">
            {tr('从服务连接到 Agent 使用，掌握配置与运行环境。', 'Manage service connectivity, Agent configuration and environments.')}
          </p>
        </div>
        <button
          className="btn overview-hero__refresh"
          disabled={instances.loading || health.loading}
          onClick={() => { void instances.reload(); void health.reload(); }}
        >
          {tr('刷新状态', 'Refresh')}
        </button>
      </section>

      <div className="overview-metrics">
        <div className={`card overview-metric overview-metric--${apiTone}`}>
          <div className="overview-metric__head">
            <span className="text-muted">{tr('管理 API', 'Management API')}</span>
            <MetricIcon tone="api" />
          </div>
          <strong>{apiStatus}</strong>
          <small>{health.error || tr('表示管理服务是否可访问', 'Indicates whether the management service is accessible')}</small>
        </div>
        <div className="card overview-metric overview-metric--instances">
          <div className="overview-metric__head">
            <span className="text-muted">{tr('服务实例', 'Service instances')}</span>
            <MetricIcon tone="instances" />
          </div>
          <strong>{instances.data ? rows.length : '—'}</strong>
          <small>{tr('已接入管理的服务环境', 'Registered service environments')}</small>
        </div>
        <div className="card overview-metric overview-metric--healthy">
          <div className="overview-metric__head">
            <span className="text-muted">{tr('组件连接正常', 'Components connected')}</span>
            <MetricIcon tone="healthy" />
          </div>
          <strong>{instances.data ? healthy.length : '—'}</strong>
          <small>Gateway · Runtime</small>
        </div>
        <div className="card overview-metric overview-metric--attention">
          <div className="overview-metric__head">
            <span className="text-muted">{tr('待检查实例', 'Instances to inspect')}</span>
            <MetricIcon tone="attention" />
          </div>
          <strong>{instances.data ? attention.length : '—'}</strong>
          <small>{tr('存在离线或未知组件', 'Offline or unknown components')}</small>
        </div>
      </div>

      <section className="card overview-cluster-entry" aria-labelledby="overview-cluster-entry-title">
        <div className="overview-cluster-entry__visual" aria-hidden="true">
          <span className="overview-cluster-entry__badge">+</span>
        </div>
        <div className="overview-cluster-entry__copy">
          <h2 id="overview-cluster-entry-title">{tr('接入服务环境', 'Connect a service environment')}</h2>
          <p>
            {tr(
              '通过向导将服务接入 Manager，配置集群准入、运行资源和 Agent。',
              'Use the wizard to connect services to Manager and configure cluster access, runtime resources, and Agents.',
            )}
          </p>
        </div>
        <button
          type="button"
          className="btn primary shrink-0 overview-cluster-entry__cta"
          onClick={() => navigate('/configuration-wizard?from=cluster')}
        >
          + {t('redesign.createCluster')}
        </button>
      </section>

      {instances.error && (
        <div className="card text-danger overview-alert" role="alert">
          {tr('无法读取实例：', 'Unable to load instances: ')}{instances.error}
        </div>
      )}

      <section className="card overview-environments" aria-labelledby="overview-environments-title">
        <div className="card-header overview-environments__header">
          <div>
            <h2 id="overview-environments-title">{tr('服务环境', 'Service environments')}</h2>
            <p className="overview-environments__hint">
              {tr('优先展示需要关注的实例，便于快速巡检。', 'Instances needing attention appear first for quick inspection.')}
            </p>
          </div>
          <button className="btn overview-environments__link" onClick={() => navigate('/instances')}>
            {tr('管理集群实例', 'Manage cluster instances')} →
          </button>
        </div>
        {instances.loading ? (
          <p role="status" className="overview-empty">{tr('正在读取服务状态…', 'Loading service status…')}</p>
        ) : instances.data && !rows.length ? (
          <p className="overview-empty text-muted">{tr('还没有接入服务实例', 'No service instances connected')}</p>
        ) : instances.data ? (
          <div className="table-wrap overview-environments__table">
            <table className="table">
              <thead>
                <tr>
                  <th>{tr('名称', 'Name')}</th>
                  <th>Gateway</th>
                  <th>Runtime</th>
                  <th>{tr('操作', 'Actions')}</th>
                </tr>
              </thead>
              <tbody>
                {[...attention, ...healthy].slice(0, 8).map(r => (
                  <tr key={r.cluster_id}>
                    <td>
                      <b>{r.cluster_name}</b>
                      <div className="text-muted text-xs">{r.namespace || '—'}</div>
                    </td>
                    <td><StatusBadge status={r.gateway_status} /></td>
                    <td><StatusBadge status={r.runtime_status} /></td>
                    <td>
                      <button className="btn ghost sm" onClick={() => navigate(`/instances/${r.cluster_id}/status`)}>
                        {tr('检查', 'Inspect')} →
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : null}
      </section>

      <WorkspaceNote
        className="overview-note"
        title={tr('从资源准备到集群配置', 'From resource preparation to cluster setup')}
      >
        {tr(
          'Agent 资源准备可复用定义，Agent 负责组合能力，集群管理负责将准入、运行资源和 Agent 绑定到实际环境。',
          'Agent resources prepare reusable definitions, Agents compose capabilities, and cluster management binds admission, runtime and Agents to a real environment.',
        )}
      </WorkspaceNote>
    </div>
  );
}
