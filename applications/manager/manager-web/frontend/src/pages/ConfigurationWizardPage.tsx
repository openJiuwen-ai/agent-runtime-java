import { useEffect, useMemo, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import { useAsync } from '../hooks/useAsync';
import { useNavigationGuard, useRouter } from '../router';
import { AgentTemplateApi, ApiError, DeploymentApi, InstanceApi } from '../services/api';
import { toast } from '../stores/uiStore';
import { bumpGuideRevision } from '../stores/guideStore';
import { templateReturnPath } from '../utils/agentFlowContext';
import { guidedClusterStage, guidedClusterWizardPath, legacyClusterWizardPath } from '../utils/clusterWizard';
import { GuidedClusterSetup } from './wizard/GuidedClusterSetup';
import { WizardStepHeading } from './wizard/WizardStepHeading';
import { DeploymentTaskForm } from './deployment/DeploymentTaskForm';
import { WizardDeploymentStatus } from './wizard/WizardDeploymentStatus';
import { clusterDeploymentWizardPath, type ClusterEntryMethod } from '../utils/clusterEntry';
import { completeClusterEntry } from '../services/clusterEntry';
import { allComponentsConnected } from '../utils/overview';
import {
  clearClusterCreationDraft, clusterCreationDraftKey, clusterCreationHosts,
  emptyClusterCreationDraft, readClusterCreationDraft, saveClusterCreationDraft,
  resolveClusterCreationHosts, updateClusterCreationNamespace, updateClusterCreationEndpoint,
  type ClusterCreationDraft,
} from '../utils/clusterCreationDraft';
import { isValidHttpUrl } from '../utils/url';
import { findUnsafeTextField } from '../utils/safeText';
import './ConfigurationWizardPage.css';

/** A saved instance ID in the URL makes the guided flow resumable without recreating it. */
export function ConfigurationWizardPage() {
  const { navigate, params } = useRouter();
  const { user } = useAuth();
  const { t } = useTranslation();
  const deploymentId = params.get('deployment');
  const legacyTarget = deploymentId ? null : legacyClusterWizardPath(params);
  const template = params.get('template') || params.get('templateId') || '';
  const returnTo = params.has('returnTo') ? templateReturnPath(params.get('returnTo')) : '';
  const draftKey = clusterCreationDraftKey(user?.user_id || '', template, returnTo);

  useEffect(() => {
    if (legacyTarget) navigate(legacyTarget, { replace: true });
  }, [legacyTarget, navigate]);

  if (legacyTarget) return <div className="card">{t('clusterWizard.create.restoring')}</div>;
  const instanceId = params.get('instance');
  const stage = guidedClusterStage(params.get('stage'));
  if (!deploymentId && instanceId && stage) return <GuidedClusterSetup key={instanceId} instanceId={instanceId} stage={stage} />;
  return <ClusterCreationForm key={draftKey} draftKey={draftKey} template={template} returnTo={returnTo} />;
}

function ClusterCreationForm({ draftKey, template, returnTo }: { draftKey: string; template: string; returnTo: string }) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const { navigate, params } = useRouter();
  const [draft, setDraft] = useState<ClusterCreationDraft>(() => {
    try { return readClusterCreationDraft(sessionStorage, draftKey); }
    catch { return { ...emptyClusterCreationDraft }; }
  });
  const [saving, setSaving] = useState(false);
  const saveInProgress = useRef(false);
  const updateSaving = (busy: boolean) => { saveInProgress.current = busy; setSaving(busy); };
  const [method, setMethod] = useState<ClusterEntryMethod | null>(null);
  const deploymentId = params.get('deployment') || '';
  const [error, setError] = useState('');
  const requestInFlight = useRef(false);
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  useNavigationGuard(() => !saveInProgress.current);
  useEffect(() => {
    const preventLoss = (event: BeforeUnloadEvent) => {
      if (saveInProgress.current) event.preventDefault();
    };
    window.addEventListener('beforeunload', preventLoss);
    return () => window.removeEventListener('beforeunload', preventLoss);
  }, []);
  const templateState = useAsync(() => template ? AgentTemplateApi.get(template) : Promise.resolve(null), [template]);
  const managerNamespace = useAsync(() => DeploymentApi.getManagerNamespace(), []);
  const deployedNamespace = (managerNamespace.data?.namespace || '').trim();
  const hosts = useMemo(() => resolveClusterCreationHosts(draft), [draft]);
  const update = (patch: Partial<ClusterCreationDraft>) => { setError(''); setDraft(value => ({ ...value, ...patch })); };
  const updateEndpoint = (key: keyof typeof hosts, value: string) => {
    setError('');
    setDraft(draft => updateClusterCreationEndpoint(draft, key, value));
  };
  const updateNamespace = (namespace: string) => {
    setError('');
    setDraft(value => updateClusterCreationNamespace(value, namespace));
  };

  // 空草稿时用管理面 NAMESPACE 预填集群名称与服务部署命名空间（并带出标准 URL）。
  useEffect(() => {
    if (!deployedNamespace) return;
    setDraft(value => {
      const nameEmpty = !value.name.trim();
      const nsEmpty = !value.namespace.trim();
      if (!nameEmpty && !nsEmpty) return value;
      let next = value;
      if (nsEmpty) next = updateClusterCreationNamespace(next, deployedNamespace);
      if (nameEmpty) next = { ...next, name: deployedNamespace };
      return next;
    });
  }, [deployedNamespace]);

  useEffect(() => {
    try { saveClusterCreationDraft(sessionStorage, draftKey, draft); } catch { /* Storage availability does not affect Manager CRUD. */ }
  }, [draft, draftKey]);

  const endpointFields = [
    { key: 'gateway' as const, label: t('clusterWizard.connection.fields.gatewayUrl'), required: true },
    { key: 'runtime' as const, label: t('clusterWizard.connection.fields.runtimeUrl'), required: true },
  ];
  const flow = [
    [t('clusterWizard.create.flow.connect.title'), t('clusterWizard.create.flow.connect.description')],
    [t('clusterWizard.create.flow.admission.title'), t('clusterWizard.create.flow.admission.description')],
    [t('clusterWizard.create.flow.agent.title'), t('clusterWizard.create.flow.agent.description')],
    [t('clusterWizard.create.flow.runtime.title'), t('clusterWizard.create.flow.runtime.description')],
    [t('clusterWizard.create.flow.verification.title'), t('clusterWizard.create.flow.verification.description')],
  ];
  const templateUnavailable = !!template && (templateState.loading || !!templateState.error || !templateState.data?.enabled);

  const create = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (requestInFlight.current || templateUnavailable) return;
    if (!draft.name.trim()) { setError(t('clusterWizard.create.errorNameRequired')); return; }
    const clusterId = draft.clusterId.trim();
    if (clusterId && !/^[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62}[A-Za-z0-9])?$/.test(clusterId)) {
      setError(t('clusterWizard.create.errorClusterIdInvalid'));
      return;
    }
    const namespace = draft.namespace.trim();
    if (!namespace) { setError(t('clusterWizard.create.errorNamespaceRequired')); return; }
    if (namespace.length > 63 || !/^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/.test(namespace)) {
      setError(t('clusterWizard.create.errorNamespaceInvalid'));
      return;
    }
    for (const field of endpointFields) {
      const value = hosts[field.key].trim();
      if (field.required && !value) { setError(t('instanceForm.fieldRequired', { field: field.label })); return; }
      if (value && !isValidHttpUrl(value)) { setError(t('instanceForm.hostInvalid', { field: field.label })); return; }
    }
    const unsafe = findUnsafeTextField([{ label: t('instanceForm.name'), value: draft.name }, { label: t('instanceForm.description'), value: draft.description }]);
    if (unsafe) { setError(t('instanceForm.unsafeText', { field: unsafe })); return; }
    requestInFlight.current = true;
    updateSaving(true);
    setError('');
    try {
      const created = await InstanceApi.create({
        ...(clusterId ? { cluster_id: clusterId } : {}),
        cluster_name: draft.name.trim(), description: draft.description.trim() || undefined,
        namespace, space_id: 'default', created_by: user?.user_id || 'manager',
        gateway_host: hosts.gateway.trim(), runtime_host: hosts.runtime.trim(),
        data: { manager_setup: { method: 'connect' } },
      });
      try { clearClusterCreationDraft(sessionStorage, draftKey); } catch { /* Creation has already succeeded. */ }
      bumpGuideRevision();
      toast('success', t('clusterWizard.create.clusterCreated'));
      const context = new URLSearchParams();
      if (template) context.set('template', template);
      if (returnTo) context.set('returnTo', returnTo);
      let next: 1 | 2 = 1;
      if (allComponentsConnected(created)) {
        try { await completeClusterEntry(created.cluster_id, 'connect'); next = 2; }
        catch { /* Resume the saved instance rather than repeating creation if marking fails. */ }
      }
      if (mounted.current) {
        updateSaving(false);
        navigate(guidedClusterWizardPath(created.cluster_id, next, context), { replace: true });
      }
    } catch (cause) {
      setError(t('clusterWizard.create.createFailedPrefix') + (cause instanceof ApiError ? cause.detail : (cause as Error).message));
    } finally {
      requestInFlight.current = false;
      updateSaving(false);
    }
  };

  const changeMethodAction = (
    <button type="button" className="btn sm" disabled={saving} onClick={() => setMethod(null)}>
      {t('clusterWizard.create.changeMethod')}
    </button>
  );

  return <div className="wizard-workspace">
    <div className="page-header page-hero wizard-header">
      <div>
        <div className="cluster-workspace-header__identity">
          <button
            type="button"
            className="btn ghost sm shrink-0"
            disabled={saving}
            onClick={() => navigate('/instances')}
            aria-label={t('clusterWizard.common.returnToClusters')}
            title={t('clusterWizard.common.returnToClusters')}
          >
            ←
          </button>
          <h1 className="page-title min-w-0">{t('clusterWizard.create.title')}</h1>
        </div>
        <p className="page-subtitle pl-3">{t('clusterWizard.create.subtitle')}</p>
      </div>
      <div className="cluster-create-header-actions">
        <span className="tag">{t('clusterWizard.create.step1Tag')}</span>
      </div>
    </div>
    {template && <section className="card mb-4 flex flex-wrap items-center justify-between gap-3">
      <div><strong>{t('clusterWizard.create.templateToBind')} · {templateState.data?.template_name || template}</strong><p className="mt-1 text-sm text-muted">{templateState.error || (templateState.loading ? t('clusterWizard.create.loadingTemplate') : !templateState.data?.enabled ? t('clusterWizard.create.templateDisabled') : t('clusterWizard.create.templateKeptForAgentStep'))}</p></div>
      <div className="flex gap-2"><button type="button" className="btn sm" disabled={saving} onClick={() => navigate(returnTo || '/agent-templates')}>{t('clusterWizard.create.returnToTemplates')}</button>{templateState.error && <button type="button" className="btn sm" onClick={() => void templateState.reload()}>{t('clusterWizard.common.retry')}</button>}</div>
    </section>}
    <div className="wizard-layout">
      <aside className="card wizard-steps">
        <h2 className="text-sm font-semibold">{t('clusterWizard.guided.setupFlow')}</h2>
        <ol className="mt-3 flex flex-col gap-1" aria-label={t('clusterWizard.guided.setupFlow')}>
          {flow.map(([title, description], index) => <li key={title} className={'wizard-step ' + (index === 0 ? 'current' : '')} aria-current={index === 0 ? 'step' : undefined}><span className="wizard-step__num">{index + 1}</span><span><strong>{title}</strong><small>{description}</small></span></li>)}
        </ol>
        <p className="mt-4 text-xs leading-5 text-muted">{t('clusterWizard.create.flowNote')}</p>
      </aside>
      <main className="wizard-main">
        {!deploymentId && !method && <>
          <WizardStepHeading title={t('clusterWizard.create.chooseMethod')} />
          <section className="card cluster-entry-methods" aria-label={t('clusterWizard.create.connectionMethods')}>
            <button type="button" className="cluster-entry-method" onClick={() => setMethod('connect')}><span className="cluster-entry-method__icon" aria-hidden="true">↗</span><span><strong>{t('clusterWizard.connection.connectExisting')}</strong><small>{t('clusterWizard.create.connectExistingHint')}</small></span><span aria-hidden="true">→</span></button>
            <button type="button" className="cluster-entry-method" onClick={() => setMethod('deploy')}><span className="cluster-entry-method__icon" aria-hidden="true">＋</span><span><strong>{t('clusterWizard.connection.deployNew')}</strong><small>{t('clusterWizard.create.deployNewHint')}</small></span><span aria-hidden="true">→</span></button>
          </section>
        </>}
        {deploymentId ? <WizardDeploymentStatus key={deploymentId} deploymentId={deploymentId} onLeave={() => navigate('/instances')} onContinue={id => navigate(guidedClusterWizardPath(id, 2, params), { replace: true })} /> : <>
        {method === 'deploy' && <>
          <WizardStepHeading title={t('clusterWizard.connection.deployNew')} description={t('clusterWizard.create.deployDescription')} actions={changeMethodAction} />
          <DeploymentTaskForm setup onBusyChange={updateSaving} onLeave={() => navigate('/instances')} onCreated={id => {
            navigate(clusterDeploymentWizardPath(id, params), { replace: true });
          }} />
        </>}
        <div hidden={method !== 'connect'}>
        <WizardStepHeading title={t('clusterWizard.connection.connectExisting')} description={t('clusterWizard.create.connectDescription')} actions={changeMethodAction} />
        <form className="card wizard-card" onSubmit={event => void create(event)}>
          <fieldset disabled={saving} className="m-0 min-w-0 border-0 p-0">
            <div className="wizard-form-grid">
              <label className="label" htmlFor="cluster-create-name">{t('clusterWizard.connection.fields.clusterName')} <span className="text-danger">*</span><input id="cluster-create-name" className="input" required maxLength={128} value={draft.name} onChange={event => update({ name: event.target.value })} placeholder={t('clusterWizard.create.namePlaceholder')} /><span className="wizard-field-help">{t('clusterWizard.create.nameHelp')}</span></label>
              <label className="label" htmlFor="cluster-create-id">{t('clusterWizard.create.clusterId')}<input id="cluster-create-id" className="input mono" maxLength={64} value={draft.clusterId} onChange={event => update({ clusterId: event.target.value })} placeholder={t('clusterWizard.create.clusterIdPlaceholder')} autoCapitalize="none" autoCorrect="off" spellCheck={false} /><span className="wizard-field-help">{t('clusterWizard.create.clusterIdHelp')}</span></label>
              <label className="label" htmlFor="cluster-create-description">{t('clusterWizard.connection.fields.description')}<input id="cluster-create-description" className="input" maxLength={4096} value={draft.description} onChange={event => update({ description: event.target.value })} placeholder={t('clusterWizard.create.descriptionPlaceholder')} /></label>
            </div>
            <div className="wizard-section-heading"><strong>{t('clusterWizard.create.connectionSection')}</strong><span>{t('clusterWizard.create.connectionSectionHint')}</span></div>
            <div className="wizard-namespace">
              <label className="label" htmlFor="cluster-create-namespace">{t('clusterWizard.connection.fields.namespace')} <span className="text-danger">*</span>
                <input id="cluster-create-namespace" className="input mono" required maxLength={63} value={draft.namespace} onChange={event => updateNamespace(event.target.value)} placeholder={t('clusterWizard.create.namespacePlaceholder')} aria-describedby="cluster-namespace-help" autoCapitalize="none" autoCorrect="off" spellCheck={false} />
              </label>
              <p id="cluster-namespace-help" className="wizard-field-help">{t('clusterWizard.create.namespaceHelp')}</p>
              {deployedNamespace && draft.namespace.trim() !== deployedNamespace && (
                <div className="wizard-namespace-suggestion">
                  <span>
                    {t('clusterWizard.create.managerNamespaceBefore')}{' '}
                    <code>{deployedNamespace}</code>
                    {t('clusterWizard.create.managerNamespaceAfter')}
                  </span>
                  <button
                    type="button"
                    className="btn sm"
                    onClick={() => updateNamespace(deployedNamespace)}
                  >
                    {t('clusterWizard.create.useNamespace')} {deployedNamespace}
                  </button>
                </div>
              )}
              <details className="wizard-namespace-help"><summary>{t('clusterWizard.create.whereIsNamespace')}</summary><p>{t('clusterWizard.create.namespaceExampleIntro')}</p><code>./deploy.sh up -n team-a</code><p>{t('clusterWizard.create.namespaceKubectlHint')}</p></details>
            </div>
            <div className="wizard-endpoints-heading"><div><h3>{t('clusterWizard.create.serviceEndpoints')}</h3><p className="wizard-field-help">{t('clusterWizard.create.serviceEndpointsHelp')}</p></div><button type="button" className="btn ghost sm" disabled={!draft.namespace.trim()} onClick={() => update({ ...clusterCreationHosts(draft.namespace), hostMode: 'manual' })}>{t('clusterWizard.create.resetStandardUrls')}</button></div>
            <div className="wizard-endpoint-fields">
              {endpointFields.map(field => <label className="label wizard-endpoint-field" key={field.key} htmlFor={'cluster-create-' + field.key}><span>{field.label} <span className="text-danger">*</span></span><input id={'cluster-create-' + field.key} className="input mono" required value={hosts[field.key]} maxLength={512} onChange={event => updateEndpoint(field.key, event.target.value)} placeholder="http://host:port" autoCapitalize="none" spellCheck={false} /></label>)}
            </div>
          </fieldset>
          {error && <p className="mt-4 text-sm text-danger break-words" role="alert">{error}</p>}
          <div className="wizard-actions"><button type="button" className="btn" disabled={saving} onClick={() => navigate('/instances')}>{t('clusterWizard.create.leaveForNow')}</button><button type="submit" className="btn primary" disabled={saving || templateUnavailable}>{saving ? t('clusterWizard.create.savingAndChecking') : t('clusterWizard.create.saveAndCheckConnections')} →</button></div>
        </form>
        </div>
        </>}
      </main>
    </div>
  </div>;
}
