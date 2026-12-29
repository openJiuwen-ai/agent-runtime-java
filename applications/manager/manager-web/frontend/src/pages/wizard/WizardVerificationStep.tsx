import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { StatusBadge } from '../../components/StatusBadge';
import type { useClusterSetupProgress } from '../../hooks/useClusterSetupProgress';
import { ApiError, InstanceApi } from '../../services/api';
import type { GuidedClusterStage } from '../../utils/clusterWizard';
import { WizardStepHeading } from './WizardStepHeading';

export function WizardVerificationStep({ check, onStage, onBack, onFinish }: { check: ReturnType<typeof useClusterSetupProgress>; onStage: (step: GuidedClusterStage) => void; onBack?: () => void; onFinish: () => void }) {
  const { t } = useTranslation();
  const [probing, setProbing] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const data = check.data;

  async function probe() {
    if (probing) return;
    setProbing(true); setError(''); setMessage('');
    try {
      await InstanceApi.probeHealth();
      await check.reload();
      setMessage(t('clusterWizard.verification.probeMessage'));
    } catch (cause) { setError(cause instanceof ApiError ? cause.detail : String(cause)); }
    finally { setProbing(false); }
  }
  return <>
    <WizardStepHeading title={t('clusterWizard.common.checkAndVerify')} description={t('clusterWizard.verification.description')} actions={<button type="button" className="btn" disabled={check.loading || probing} onClick={() => void probe()}>{probing ? t('clusterWizard.common.checking') : t('clusterWizard.common.checkConnections')}</button>} />
    <section className="card wizard-card">
    {check.loading && !data && <p role="status" className="mt-4 text-muted">{t('clusterWizard.verification.loading')}</p>}
    {check.error && <div className="mt-4"><p className="text-danger" role="alert">{check.error}</p><button type="button" className="btn sm mt-2" onClick={() => void check.reload()}>{t('clusterWizard.verification.retryLoad')}</button></div>}
    {data && <div className="wizard-verification__checks">
      {([
        [2, data.admission.total > 0, t('clusterWizard.common.clusterAdmission'), t('clusterWizard.verification.admissionAllowRules', { users: data.admission.users, orgs: data.admission.orgs })],
        [3, data.agents.total > 0, t('clusterWizard.common.agentResources'), t('clusterWizard.verification.agentCount', { count: data.agents.total })],
        [4, data.runtime.total > 0, t('clusterWizard.common.runtimeResources'), t('clusterWizard.verification.runtimeCount', { count: data.runtime.total })],
      ] as const).map(([step, ready, title, detail]) => <div key={step} className={'wizard-verification__check ' + (ready ? 'is-ready' : '')}><span className="wizard-verification__icon">{ready ? '✓' : '!'}</span><div><strong className="text-sm">{title}</strong><p>{detail}</p></div><button type="button" className="btn sm" onClick={() => onStage(step)}>{t('clusterWizard.verification.reviewAndEdit')}</button></div>)}
      <div className={'wizard-verification__check ' + (data.connected ? 'is-ready' : '')}><span className="wizard-verification__icon">{data.connected ? '✓' : '!'}</span><div><strong className="text-sm">{t('clusterWizard.verification.componentConnectivity')}</strong><div className="wizard-verification__components">{[['Gateway', data.instance.gateway_status], ['Runtime', data.instance.runtime_status]].map(([label, status]) => <span key={label}>{label}<StatusBadge status={status || 'pending'} /></span>)}</div><p>{t('clusterWizard.verification.connectivityHint')}</p></div><button type="button" className="btn sm" onClick={() => onStage(1)}>{t('clusterWizard.verification.connectionSettings')}</button></div>

    </div>}
    <div className="wizard-verification__notice">{t('clusterWizard.verification.userConsoleNotice')}</div>
    {message && <p className="mt-3 text-sm text-muted" role="status">{message}</p>}{error && <p role="alert" className="mt-3 text-sm text-danger">{error}</p>}
    <div className="wizard-actions">
      {onBack ? <button type="button" className="btn" onClick={onBack}>← {t('clusterWizard.common.previousStep')}</button> : <span />}
      <button type="button" className="btn" onClick={onFinish}>{t('clusterWizard.verification.returnToWorkspace')}</button>
    </div>
    </section>
  </>;
}