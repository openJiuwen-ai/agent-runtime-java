import { useTranslation } from 'react-i18next';
import { SwarmflowPolicyTab } from './SwarmflowPolicyTab';
import './QuotaSections.css';

interface Props {
  instanceId: string;
}

export function SwarmflowPanel({ instanceId }: Props) {
  const { t } = useTranslation();

  return (
    <div className="quota-sections">
      <section
        className="quota-section"
        aria-label={t('instanceDetail.teamSwarmflow.tabs.policy')}
      >
        <SwarmflowPolicyTab instanceId={instanceId} />
      </section>
    </div>
  );
}
