import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAsync } from '../../hooks/useAsync';
import { useClusterSetupProgress } from '../../hooks/useClusterSetupProgress';
import { useNavigationGuard, useRouter } from '../../router';
import { InstanceApi } from '../../services/api';
import type { InstanceDetail } from '../../types';
import { guidedClusterWizardPath, type GuidedClusterStage } from '../../utils/clusterWizard';
import { completedClusterSetupStages } from '../../utils/clusterSetupProgress';
import { clusterDeploymentWizardPath, clusterEntryState } from '../../utils/clusterEntry';
import { WizardAdmissionStep } from './WizardAdmissionStep';
import { WizardRuntimeStep } from './WizardRuntimeStep';
import { WizardAgentStep } from './WizardAgentStep';
import { WizardVerificationStep } from './WizardVerificationStep';
import { WizardConnectionStep } from './WizardConnectionStep';
import './GuidedClusterSetup.css';

export function GuidedClusterSetup({ instanceId, stage }: { instanceId: string; stage: GuidedClusterStage }) {
  const { t } = useTranslation();
  const { navigate, params } = useRouter();
  const instance = useAsync(() => InstanceApi.get(instanceId), [instanceId]);
  const [lastInstance, setLastInstance] = useState<InstanceDetail | null>(null);
  const [visited, setVisited] = useState<Set<number>>(() => new Set([stage]));
  const [pending, setPending] = useState<Record<number, boolean>>({});
  const [revision, setRevision] = useState(0);
  const progress = useClusterSetupProgress(instanceId, revision);
  const pendingRef = useRef(pending);
  const stageRef = useRef(stage);
  const mounted = useRef(true);
  pendingRef.current = pending;
  stageRef.current = stage;
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  const updatePending = useCallback((step: number, busy: boolean) => setPending(value => value[step] === busy ? value : { ...value, [step]: busy }), []);
  const pending1 = useCallback((busy: boolean) => updatePending(1, busy), [updatePending]);
  const pending2 = useCallback((busy: boolean) => updatePending(2, busy), [updatePending]);
  const pending3 = useCallback((busy: boolean) => updatePending(3, busy), [updatePending]);
  const pending4 = useCallback((busy: boolean) => updatePending(4, busy), [updatePending]);
  useEffect(() => { if (instance.data) setLastInstance(instance.data); }, [instance.data]);
  const currentInstance = instance.data ?? lastInstance;
  const entry = currentInstance ? clusterEntryState(currentInstance) : null;
  const deploymentId = entry?.needsVerification ? entry.deploymentId : '';
  const waitingForConnection = entry?.needsVerification === true;
  const completed = !progress.loading && !progress.error && progress.data ? completedClusterSetupStages(progress.data) : null;

  useEffect(() => {
    if (!instance.data) return;
    if (deploymentId) {
      navigate(clusterDeploymentWizardPath(deploymentId, params), { replace: true });
    } else if (waitingForConnection && stage !== 1) {
      navigate(guidedClusterWizardPath(instanceId, 1, params), { replace: true });
    }
  }, [instance.data, deploymentId, waitingForConnection, stage, params, instanceId, navigate]);
  useNavigationGuard(target => {
    const url = new URL(target, window.location.origin);
    if (url.pathname === '/configuration-wizard' && url.searchParams.get('instance') === instanceId) return true;
    if (!Object.values(pendingRef.current).some(Boolean)) return true;
    return window.confirm(t('clusterWizard.guided.leaveConfirm'));
  });

  useEffect(() => { setVisited(value => new Set([...value, stage])); }, [stage]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (Object.values(pendingRef.current).some(Boolean)) { event.preventDefault(); event.returnValue = ''; }
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, []);

  function go(next: GuidedClusterStage, connectionJustVerified = false) {
    if (waitingForConnection && next !== 1 && !connectionJustVerified) return;
    setVisited(value => new Set([...value, next]));
    navigate(guidedClusterWizardPath(instanceId, next, params), { replace: true });
  }
  function saved(source: GuidedClusterStage, next: GuidedClusterStage) {
    if (!mounted.current) return;
    updatePending(source, false);
    setRevision(value => value + 1);
    if (source === 1) {
      void instance.reload().then(() => {
        if (mounted.current && stageRef.current === 1) go(next, true);
      });
      return;
    }
    void instance.reload();
    // A slow save must not pull the user away from a different step they opened meanwhile.
    if (stageRef.current === source) go(next);
  }
  function leave() {
    navigate('/instances/' + encodeURIComponent(instanceId) + '/cluster-config');
  }
  function returnToClusters() {
    navigate('/instances');
  }
  const steps = [
    [t('clusterWizard.guided.steps.connect.title'), t('clusterWizard.guided.steps.connect.description')],
    [t('clusterWizard.guided.steps.admission.title'), t('clusterWizard.guided.steps.admission.description')],
    [t('clusterWizard.guided.steps.agent.title'), t('clusterWizard.guided.steps.agent.description')],
    [t('clusterWizard.guided.steps.runtime.title'), t('clusterWizard.guided.steps.runtime.description')],
    [t('clusterWizard.guided.steps.verification.title'), t('clusterWizard.guided.steps.verification.description')],
  ];

  return <div className="wizard-workspace guided-cluster">
    <header className="page-header page-hero wizard-header">
      <div>
        <div className="cluster-workspace-header__identity">
          <button
            type="button"
            className="btn ghost sm shrink-0"
            onClick={returnToClusters}
            aria-label={t('clusterWizard.common.returnToClusters')}
            title={t('clusterWizard.common.returnToClusters')}
          >
            ←
          </button>
          <h1 className="page-title min-w-0">
            {t('clusterWizard.guided.configureCluster')} · {currentInstance?.cluster_name || instanceId}
          </h1>
        </div>
      </div>
      <span className="tag">{t('clusterWizard.guided.stepOf', { stage })}</span>
    </header>
    <div className="wizard-layout">
      <aside className="card wizard-steps">
        <h2 className="text-sm font-semibold">{t('clusterWizard.guided.setupFlow')}</h2>
        <ol className="mt-3 flex flex-col gap-1" aria-label={t('clusterWizard.guided.setupFlow')}>{steps.map(([title, description], index) => {
          const step = (index + 1) as GuidedClusterStage;
          const complete = Boolean(!waitingForConnection && (completed?.[step] || (step === 1 && entry?.verified)) && !pending[step] && (step !== 5 || !Object.values(pending).some(Boolean)));
          return <li key={step}><button type="button" className={'wizard-step ' + (stage === step ? 'current ' : '') + (complete ? 'is-complete' : '')} aria-current={stage === step ? 'step' : undefined} disabled={step > 1 && waitingForConnection} onClick={() => go(step)}><span className="wizard-step__num" aria-label={complete ? (step === 5 ? t('clusterWizard.guided.configAndChecksPassed') : t('clusterWizard.guided.configSaved')) : String(step)}>{complete ? '✓' : step}</span><span><strong>{title}</strong><small>{description}</small>{pending[step] && <small className="text-accent">{t('clusterWizard.common.unsavedSettings')}</small>}</span></button></li>;
        })}</ol>
      </aside>
      <main className="wizard-main">
        {(instance.loading && !currentInstance) || deploymentId || (waitingForConnection && stage !== 1) ? <section className="card wizard-card" role="status">{t('clusterWizard.guided.loadingConnectionStatus')}</section> : !currentInstance ? <section className="card wizard-card"><p role="alert" className="text-danger">{instance.error || t('clusterWizard.guided.clusterUnavailable')}</p><button className="btn mt-3" onClick={() => void instance.reload()}>{t('clusterWizard.common.retry')}</button></section> : <>
          {instance.error && <div className="card mb-4" role="alert"><p className="text-danger">{t('clusterWizard.guided.refreshFailedPrefix')}{instance.error}</p><button type="button" className="btn sm mt-2" onClick={() => void instance.reload()}>{t('clusterWizard.common.retry')}</button></div>}
          {visited.has(1) && <div hidden={stage !== 1}><WizardConnectionStep instance={currentInstance} onSaved={() => saved(1, 2)} onBusyChange={pending1} /></div>}
          {visited.has(2) && <div hidden={stage !== 2}><WizardAdmissionStep instanceId={instanceId} active={stage === 2} revision={revision} onSaved={() => saved(2, 3)} onBack={() => go(1)} onDeferred={() => go(3)} onBusyChange={pending2} /></div>}
          {visited.has(3) && <div hidden={stage !== 3}><WizardAgentStep instanceId={instanceId} active={stage === 3} revision={revision} initialTemplateId={params.get('template') || params.get('templateId') || undefined} onSaved={() => saved(3, 4)} onBack={() => go(2)} onBusyChange={pending3} /></div>}
          {visited.has(4) && <div hidden={stage !== 4}><WizardRuntimeStep instanceId={instanceId} active={stage === 4} revision={revision} onSaved={() => saved(4, 5)} onBack={() => go(3)} onBusyChange={pending4} /></div>}
          {stage === 5 && <WizardVerificationStep check={progress} onStage={go} onBack={() => go(4)} onFinish={leave} />}
        </>}
      </main>
    </div>
  </div>;
}