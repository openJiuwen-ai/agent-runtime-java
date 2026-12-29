import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useHref } from 'react-router-dom';
import { StatusBadge } from '../../components/StatusBadge';
import { ApiError, DeploymentApi, InstanceApi } from '../../services/api';
import { completeClusterEntry } from '../../services/clusterEntry';
import type { DeploymentTaskDetail, InstanceDetail } from '../../types';
import { allComponentsConnected } from '../../utils/overview';
import { DeploymentStatusBadge } from '../deployment/deploymentStatus';
import { WizardStepHeading } from './WizardStepHeading';
import './WizardDeploymentStatus.css';

interface Props {
  deploymentId: string;
  onContinue: (instanceId: string) => void;
  onLeave: () => void;
}

const POLL_INTERVAL_MS = 3000;
const REGISTRATION_WAIT_MS = 60_000;
const HEALTH_WAIT_MS = 120_000;
const PHASE_ORDER = ['validate', 'render', 'preflight', 'apply'] as const;
const TERMINAL_STATUSES = new Set(['success', 'failed', 'cancelled', 'interrupted']);

function messageOf(cause: unknown) {
  if (cause instanceof ApiError) return cause.detail || cause.message;
  return cause instanceof Error ? cause.message : String(cause);
}

function isDeploymentComplete(detail: DeploymentTaskDetail | null) {
  return detail?.status.toLowerCase() === 'success' && (detail.action || detail.params?.action || 'up') !== 'down';
}

interface ProgressState {
  detail: DeploymentTaskDetail | null;
  instance: InstanceDetail | null;
  checking: boolean;
  taskError: string;
  healthError: string;
  waitingTooLong: 'registration' | 'health' | null;
}

const INITIAL_PROGRESS: ProgressState = {
  detail: null, instance: null, checking: true, taskError: '', healthError: '', waitingTooLong: null,
};

/** The task can finish before registration does. Advance only after reading both service statuses. */
export function WizardDeploymentStatus({ deploymentId, onContinue, onLeave }: Props) {
  const { t } = useTranslation();
  const taskHref = useHref(`/manager/deployments/${encodeURIComponent(deploymentId)}`);
  const [state, setState] = useState(INITIAL_PROGRESS);
  const [revision, setRevision] = useState(0);
  const [probing, setProbing] = useState(false);
  const [probeError, setProbeError] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const saveInFlight = useRef(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let registrationStarted: number | null = null;
    let healthStarted: number | null = null;
    setState(previous => previous.detail?.deployment_id === deploymentId
      ? { ...previous, checking: true, taskError: '', healthError: '', waitingTooLong: null }
      : INITIAL_PROGRESS);

    async function tick() {
      let detail: DeploymentTaskDetail;
      try {
        detail = await DeploymentApi.get(deploymentId);
      } catch (cause) {
        if (!cancelled) {
          setState(previous => ({ ...previous, checking: false, taskError: messageOf(cause), instance: null, healthError: '' }));
          if (!(cause instanceof ApiError && [401, 403, 404].includes(cause.status))) {
            timer = setTimeout(() => void tick(), POLL_INTERVAL_MS);
          }
        }
        return;
      }
      if (cancelled) return;
      const status = detail.status.toLowerCase();
      const deployed = isDeploymentComplete(detail);
      let instance: InstanceDetail | null = null;
      let healthError = '';
      let waitingTooLong: ProgressState['waitingTooLong'] = null;
      let poll = !TERMINAL_STATUSES.has(status);

      if (deployed && !detail.instance_jid && !detail.progress?.auto_register) {
        registrationStarted ??= Date.now();
        waitingTooLong = Date.now() - registrationStarted >= REGISTRATION_WAIT_MS ? 'registration' : null;
        poll = !waitingTooLong;
      }
      if (deployed && detail.instance_jid) {
        try {
          instance = await InstanceApi.get(detail.instance_jid);
        } catch (cause) {
          healthError = messageOf(cause);
        }
        if (cancelled) return;
        const connected = instance && allComponentsConnected(instance);
        if (connected) healthStarted = null;
        else healthStarted ??= Date.now();
        waitingTooLong = healthStarted !== null && Date.now() - healthStarted >= HEALTH_WAIT_MS ? 'health' : null;
        poll = !waitingTooLong;
      }
      setState({ detail, instance, checking: false, taskError: '', healthError, waitingTooLong });
      if (poll) timer = setTimeout(() => void tick(), POLL_INTERVAL_MS);
    }
    void tick();
    return () => { cancelled = true; clearTimeout(timer); };
  }, [deploymentId, revision]);

  async function probe() {
    if (probing) return;
    setProbing(true);
    setProbeError('');
    try {
      await InstanceApi.probeHealth();
      if (mounted.current) refresh();
    } catch (cause) {
      if (mounted.current) setProbeError(messageOf(cause));
    } finally {
      if (mounted.current) setProbing(false);
    }
  }

  function refresh() {
    setProbeError('');
    setState(previous => ({ ...previous, checking: true }));
    setRevision(value => value + 1);
  }

  const { detail, instance, taskError, healthError, waitingTooLong } = state;
  const status = detail?.status.toLowerCase() || 'pending';
  const deployed = isDeploymentComplete(detail);
  const ready = Boolean(deployed && detail?.instance_jid && instance?.cluster_id === detail.instance_jid
    && allComponentsConnected(instance) && !taskError && !healthError && !probeError && !probing && !state.checking);
  const components = Object.entries(detail?.progress?.components || {}).sort((a, b) => a[1].index - b[1].index);
  const failed = ['failed', 'cancelled', 'interrupted'].includes(status);

  async function continueToAdmission() {
    const instanceId = detail?.instance_jid;
    if (!ready || !instanceId || saveInFlight.current) return;
    saveInFlight.current = true;
    setSaving(true);
    setSaveError('');
    try {
      await completeClusterEntry(instanceId, 'deploy');
    } catch (cause) {
      if (mounted.current) {
        setSaveError(messageOf(cause));
        refresh();
      }
      return;
    } finally {
      saveInFlight.current = false;
      if (mounted.current) setSaving(false);
    }
    if (mounted.current) onContinue(instanceId);
  }

  let summary = t('clusterWizard.deployment.summaryPending');
  if (status === 'running') summary = t('clusterWizard.deployment.summaryRunning');
  if (failed) summary = t('clusterWizard.deployment.summaryFailed');
  if (status === 'success' && !deployed) summary = t('clusterWizard.deployment.summaryDown');
  if (deployed) {
    summary = ready
      ? t('clusterWizard.deployment.summaryReady')
      : detail?.instance_jid
        ? t('clusterWizard.deployment.summaryWaitingHealth')
        : t('clusterWizard.deployment.summaryWaitingRegistration');
    if (detail?.progress?.auto_register && !detail.instance_jid) summary = t('clusterWizard.deployment.summaryRegistrationFailed');
  }

  return <>
    <WizardStepHeading
      title={t('deployments.progress.title')}
      actions={<a className="btn sm" href={taskHref} target="_blank" rel="noopener noreferrer">{t('clusterWizard.deployment.viewTaskLogs')} ↗</a>}
    />
    <section className="card wizard-card wizard-deployment-status">
      <div className="wizard-deployment-status__summary">
        <div>
          <h3>{detail?.cluster_name || t('clusterWizard.deployment.newClusterTask')}</h3>
          <p className="mono">{detail?.namespace ? `${detail.namespace} · ` : ''}{deploymentId}</p>
        </div>
        {detail && <DeploymentStatusBadge status={status} spinning={status === 'running'} />}
      </div>
      {!taskError && <p className="wizard-deployment-status__message" role="status">{state.checking ? t('clusterWizard.deployment.loading') : summary}</p>}
      {taskError && <p className="text-sm text-danger" role="alert">{t('clusterWizard.deployment.loadFailedPrefix')}{taskError}</p>}
      {detail && <ol className="wizard-deployment-status__phases" aria-label={t('deployments.progress.title')}>
        {PHASE_ORDER.map(phase => {
          const phaseState = detail.progress?.phases?.[phase] || '';
          return <li key={phase} className={`wizard-deployment-status__phase ${phaseState ? `is-${phaseState}` : ''}`}>
            <span aria-hidden>{phaseState === 'ok' ? '✓' : phaseState === 'fail' ? '!' : phaseState === 'start' ? '…' : '○'}</span>
            <strong>{t(`deployments.phase.${phase}`)}</strong>
            <small>{phaseState === 'ok' ? t('clusterWizard.deployment.phaseDone') : phaseState === 'fail' ? t('clusterWizard.deployment.phaseFailed') : phaseState === 'start' ? t('clusterWizard.deployment.phaseInProgress') : t('clusterWizard.deployment.phaseWaiting')}</small>
          </li>;
        })}
      </ol>}
      {components.length > 0 && <div className="wizard-deployment-status__components">
        <h4>{t('deployments.progress.components')}</h4>
        {components.map(([name, item]) => <div key={name}>
          <span className={item.state === 'ok' ? 'text-ok' : item.state === 'fail' ? 'text-danger' : 'text-muted'} aria-hidden>
            {item.state === 'ok' ? '✓' : item.state === 'fail' ? '!' : '…'}
          </span>
          <strong>{name}</strong>
          {item.total > 0 && <span className="mono text-muted">{item.index}/{item.total}</span>}
          {item.message && <p className={item.state === 'fail' ? 'text-danger' : 'text-muted'}>{item.message}</p>}
        </div>)}
      </div>}
      {detail?.error_summary && <p role="alert" className="text-sm text-danger whitespace-pre-wrap break-words mt-4">{detail.error_summary}</p>}
      {detail?.progress?.auto_register && <p className="text-sm text-muted mt-4 break-words">{detail.progress.auto_register}</p>}
      {deployed && detail?.instance_jid && <div className="wizard-deployment-status__health">
        <div className="wizard-deployment-status__health-title">
          <h4>{t('clusterWizard.deployment.healthTitle')}</h4>
          <button type="button" className="btn sm" disabled={probing || state.checking || saving} onClick={() => void probe()}>
            {probing ? t('clusterWizard.common.checking') : t('clusterWizard.common.checkConnectionsAgain')}
          </button>
        </div>
        <div className="wizard-deployment-status__health-items">
          <span>Gateway<StatusBadge status={instance?.gateway_status || 'pending'} /></span>
          <span>Runtime<StatusBadge status={instance?.runtime_status || 'pending'} /></span>
        </div>
        {healthError && <p role="alert" className="text-danger">{t('clusterWizard.deployment.loadComponentFailedPrefix')}{healthError}</p>}
        {probeError && <p role="alert" className="text-danger">{t('clusterWizard.deployment.probeFailedPrefix')}{probeError}</p>}
      </div>}
      {waitingTooLong && <p role="status" className="wizard-deployment-status__notice">
        {waitingTooLong === 'registration'
          ? t('clusterWizard.deployment.registrationWait')
          : t('clusterWizard.deployment.healthWait')}
      </p>}
      {saveError && <p className="mt-4 text-sm text-danger break-words" role="alert">{t('clusterWizard.deployment.saveConfirmFailedPrefix')}{saveError}</p>}
      <div className="wizard-actions">
        <div className="flex flex-wrap gap-2">
          <button type="button" className="btn" disabled={saving} onClick={onLeave}>{t('clusterWizard.deployment.leaveForNow')}</button>
          <button type="button" className="btn" disabled={state.checking || probing || saving} onClick={refresh}>{t('common.refresh')}</button>
        </div>
        <button type="button" className="btn primary" disabled={!ready || saving} onClick={() => void continueToAdmission()}>
          {saving ? t('clusterWizard.deployment.savingConfirm') : `${t('clusterWizard.common.continueClusterAdmissionPlain')} →`}
        </button>
      </div>
    </section>
  </>;
}