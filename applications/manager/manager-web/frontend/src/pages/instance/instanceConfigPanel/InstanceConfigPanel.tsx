import { useTranslation } from 'react-i18next';
import { useRouter } from '../../../router';
import { LogMaskingTab } from './LogMaskingTab';
import { LoggingTab } from './LoggingTab';
import { AuditLogTab } from './AuditLogTab';
import { OtherConfigTab } from './OtherConfigTab';

type ConfigTabKey = 'logMasking' | 'logging' | 'auditLog' | 'other';

interface Props {
  instanceId: string;
}

export function InstanceConfigPanel({ instanceId }: Props) {
  const { t } = useTranslation();
  const { path, params, navigate } = useRouter();
  const requestedTabRaw = params.get('configTab');
  // 旧链接：advanced → 其他配置；cronPolicy 入口在 other-settings?setting=cron-quota
  // contentMasking 旧书签由路由规范化到 other-settings?setting=content-masking
  const requestedTab = requestedTabRaw === 'advanced' ? 'other' : requestedTabRaw;
  const tab: ConfigTabKey = (
    ['logging', 'auditLog', 'other'] as string[]
  ).includes(requestedTab || '')
    ? (requestedTab as ConfigTabKey)
    : 'logMasking';
  const setTab = (nextTab: ConfigTabKey) => {
    const query = new URLSearchParams(params);
    query.set('configTab', nextTab);
    navigate(`${path}?${query}`);
  };

  const tabs: { key: ConfigTabKey; label: string }[] = [
    { key: 'logMasking', label: t('instanceConfig.tabs.logMasking') },
    // 内容脱敏入口在「其他设置」区段（ClusterOtherSettingsPanel），不在本页签组
    { key: 'logging', label: t('instanceConfig.tabs.logging') },
    { key: 'auditLog', label: t('instanceConfig.tabs.auditLog') },
    { key: 'other', label: t('instanceConfig.tabs.other') },
  ];

  return (
    <div className="flex flex-col gap-4">
      <div className="tabs-bar">
        {tabs.map((it) => (
          <button
            key={it.key}
            onClick={() => setTab(it.key)}
            className={`tab ${tab === it.key ? 'active' : ''}`}
          >
            {it.label}
          </button>
        ))}
      </div>

      <div>
        {tab === 'logMasking' && <LogMaskingTab instanceId={instanceId} />}
        {tab === 'logging' && <LoggingTab instanceId={instanceId} />}
        {tab === 'auditLog' && <AuditLogTab instanceId={instanceId} />}
        {tab === 'other' && <OtherConfigTab instanceId={instanceId} />}
      </div>
    </div>
  );
}
