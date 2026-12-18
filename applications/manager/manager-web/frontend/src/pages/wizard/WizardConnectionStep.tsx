import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError, InstanceApi } from '../../services/api';
import type { InstanceDetail } from '../../types';
import { isValidHttpUrl } from '../../utils/url';
import { findUnsafeTextField } from '../../utils/safeText';
import { WizardStepHeading } from './WizardStepHeading';
import { clusterEntryState } from '../../utils/clusterEntry';
import { completeClusterEntry } from '../../services/clusterEntry';
import { allComponentsConnected } from '../../utils/overview';

const fields = ['cluster_name', 'description', 'namespace', 'gateway_host', 'runtime_host'] as const;
const values = (instance: InstanceDetail) => Object.fromEntries(fields.map(key => [key, instance[key] || ''])) as Record<typeof fields[number], string>;

export function WizardConnectionStep({ instance, onSaved, onBusyChange }: { instance: InstanceDetail; onSaved: () => void; onBusyChange: (value: boolean) => void }) {
  const { t } = useTranslation();
  const [baseline, setBaseline] = useState(() => values(instance));
  const [draft, setDraft] = useState(baseline);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [savedLock, setSavedLock] = useState(false);
  const requestPending = useRef(false);
  const entry = clusterEntryState(instance);
  const locked = savedLock || entry.locked;
  const dirty = !locked && fields.some(key => baseline[key] !== draft[key]);
  useEffect(() => { onBusyChange(dirty || saving); }, [dirty, saving, onBusyChange]);
  const labels = [
    t('clusterWizard.connection.fields.clusterName'),
    t('clusterWizard.connection.fields.description'),
    t('clusterWizard.connection.fields.namespace'),
    t('clusterWizard.connection.fields.gatewayUrl'),
    t('clusterWizard.connection.fields.runtimeUrl'),
  ];
  let description = t('clusterWizard.connection.descRegistered');
  if (entry.needsVerification) {
    description = locked
      ? t('clusterWizard.connection.descLockedRecheck')
      : t('clusterWizard.connection.descReviewLock');
  } else if (locked) {
    description = t('clusterWizard.connection.descLockedContinue');
  }
  async function save(event: FormEvent) {
    event.preventDefault();
    if (requestPending.current) return;
    if (entry.verified || savedLock) { onSaved(); return; }
    setError('');
    if (!draft.cluster_name.trim() || !/^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/.test(draft.namespace) || draft.namespace.length > 63) {
      setError(t('clusterWizard.connection.errorClusterNamespace'));
      return;
    }
    const unsafe = findUnsafeTextField([{ label: labels[0], value: draft.cluster_name }, { label: labels[1], value: draft.description }]);
    if (unsafe) { setError(t('clusterWizard.connection.errorUnsafePrefix') + unsafe); return; }
    for (const key of fields.slice(3)) {
      if (!isValidHttpUrl(draft[key])) { setError(t('clusterWizard.connection.errorInvalidUrlPrefix') + labels[fields.indexOf(key)]); return; }
    }
    requestPending.current = true;
    setSaving(true);
    try {
      if (dirty) { const saved = await InstanceApi.update(instance.cluster_id, draft); setBaseline(values(saved)); setDraft(values(saved)); }
      if (entry.needsVerification) {
        if (!allComponentsConnected(instance) || dirty) await InstanceApi.probeHealth();
        await completeClusterEntry(instance.cluster_id, entry.method);
        setSavedLock(true);
      }
      onSaved();
    } catch (cause) { setError(cause instanceof ApiError ? cause.detail : String(cause)); }
    finally { requestPending.current = false; setSaving(false); }
  }
  return <>
    <WizardStepHeading title={entry.method === 'deploy' ? t('clusterWizard.connection.deployNew') : t('clusterWizard.connection.connectExisting')} description={description} />
    <form className="card wizard-card" onSubmit={event => void save(event)}>
    <fieldset disabled={saving || locked} className="m-0 min-w-0 border-0 p-0"><div className="wizard-form-grid">{fields.map((key, index) => <label className={'label ' + (index > 2 ? 'wizard-form-wide' : '')} key={key}>{labels[index]}{index !== 1 && ' *'}<input className={'input ' + (index > 1 ? 'mono' : '')} maxLength={index === 0 ? 128 : index === 1 ? 4096 : index === 2 ? 63 : 512} required={index !== 1} value={draft[key]} onChange={event => setDraft(value => ({ ...value, [key]: event.target.value }))} />{index === 2 && !locked && <span className="wizard-field-help">{t('clusterWizard.connection.namespaceHelp')}</span>}</label>)}</div></fieldset>
    {error && <p role="alert" className="text-danger mt-4">{error}</p>}
    <div className="wizard-actions"><span className="text-sm text-muted">{locked ? t('clusterWizard.connection.readOnlyHint') : t('clusterWizard.connection.updateHint')}</span><button className="btn primary" disabled={saving}>{saving ? t('clusterWizard.common.savingShort') : locked ? t('clusterWizard.common.continueClusterAdmission') : entry.needsVerification ? t('clusterWizard.connection.saveAndCheck') : t('clusterWizard.connection.saveAndContinue')}</button></div>
    </form>
  </>;
}