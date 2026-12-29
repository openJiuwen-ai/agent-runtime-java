import { useTranslation } from 'react-i18next';
import { useRouter } from '../../router';
import { McpTemplatesPage } from './McpTemplatesPage';
import { SourceConfigTemplatesPage } from './SourceConfigTemplatesPage';

type McpTab = 'services' | 'sources';

/** 连接器合页：预置连接器 + 连接器源（自定义连接器权限在 Agent 模板）。 */
export function McpConnectorsPage() {
  const { t } = useTranslation();
  const { params, navigate } = useRouter();
  const rawTab = params.get('tab');
  // 兼容旧书签 ?tab=custom → 回落到预置连接器
  const tab: McpTab = rawTab === 'sources' ? 'sources' : 'services';
  const setTab = (next: McpTab) => {
    if (next === 'sources') navigate('/mcp-templates?tab=sources');
    else navigate('/mcp-templates');
  };

  const header = (
    <div className="min-w-[12rem] max-w-[32rem] shrink-0">
      <div className="page-title truncate" title={t('mcpConnectors.title')}>
        {t('mcpConnectors.title')}
      </div>
      <div className="page-subtitle truncate" title={t('mcpConnectors.subtitle')}>
        {t('mcpConnectors.subtitle')}
      </div>
    </div>
  );
  const tabs = (
    <div className="tabs-bar max-w-full overflow-x-auto" role="tablist" aria-label={t('mcpConnectors.title')}>
      <button
        type="button"
        role="tab"
        aria-selected={tab === 'services'}
        className={`tab ${tab === 'services' ? 'active' : ''}`}
        onClick={() => setTab('services')}
      >
        {t('mcpConnectors.tabServices')}
      </button>
      <button
        type="button"
        role="tab"
        aria-selected={tab === 'sources'}
        className={`tab ${tab === 'sources' ? 'active' : ''}`}
        onClick={() => setTab('sources')}
      >
        {t('mcpConnectors.tabSources')}
      </button>
    </div>
  );

  if (tab === 'sources') {
    return (
      <SourceConfigTemplatesPage
        embedded
        header={header}
        tabs={tabs}
        fixedKind="connector"
      />
    );
  }
  return <McpTemplatesPage embedded header={header} tabs={tabs} />;
}
