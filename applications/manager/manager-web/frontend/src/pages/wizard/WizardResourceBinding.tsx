import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../../auth/AuthContext';
import { useAsync } from '../../hooks/useAsync';
import { DateTimePicker } from '../../components/DateTimePicker';
import { EditorPresentationProvider, InlineEditorProvider } from '../../components/InlineEditorContext';
import { MatchExprEditor } from '../../components/MatchExprEditor';
import { AgentTemplateModal } from '../templates/AgentTemplateModal';
import { ServiceConfigTemplateModal } from '../templates/ServiceConfigTemplateModal';
import {
  AgentTemplateApi, InstanceAgentResourceApi, InstanceServiceResourceApi,
  ServiceConfigTemplateApi, type AgentTemplate, type InstanceAgentResource, type InstanceServiceResource,
} from '../../services/api';
import type { ServiceConfigTemplate } from '../../types';
import { collectPages } from '../../utils/overview';
import { initialWizardResource, matchingAttemptResource, runtimePriorityConflict } from '../../utils/wizardResources';
import { agentResourceUpdateBody, resourceExpiryForUpdate, serviceResourceUpdateBody } from '../../utils/instanceResourceUpdate';
import { AGENT_RESOURCE_MATCH_FIELDS, matchExprToEditorString, parseMatchExpr, validateMatchExprModel } from '../../utils/matchExpr';
import { bumpGuideRevision } from '../../stores/guideStore';
import './WizardResources.css';
import { WizardStepHeading } from './WizardStepHeading';

type Resource = InstanceAgentResource | InstanceServiceResource;
type Template = AgentTemplate | ServiceConfigTemplate;
interface Draft {
  resourceId: string; templateId: string; name: string; description: string; scope: string;
  priority: number; enabled: boolean; expiresAt: string;
}
export interface WizardResourceProps {
  instanceId: string;
  initialTemplateId?: string;
  active?: boolean;
  revision?: number;
  onSaved: () => void;
  onBack?: () => void;
  onBusyChange?: (busy: boolean) => void;
}
const emptyDraft = (): Draft => ({ resourceId: '', templateId: '', name: '', description: '', scope: '', priority: 0, enabled: true, expiresAt: '' });
function expiryInput(value: string | null): string {
  if (!value) return '';
  const date = new Date(value);
  return Number.isFinite(date.getTime()) ? new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16) : '';
}
function resourceDraft(row: Resource): Draft {
  return { ...emptyDraft(), resourceId: row.resource_id, templateId: row.ref_template_id, name: row.resource_name ?? '', description: row.resource_desc ?? '', scope: matchExprToEditorString(row.match_expr), priority: 'priority' in row ? row.priority : 0, enabled: row.enabled, expiresAt: expiryInput(row.expires_at) };
}
function errorMessage(error: unknown) { return error instanceof Error ? error.message : String(error); }

/** Both resource steps keep their own draft mounted while full template editors run inline. */
export function WizardResourceBinding({ kind, instanceId, initialTemplateId, active = true, revision = 0, onSaved, onBack, onBusyChange }: WizardResourceProps & { kind: 'runtime' | 'agent' }) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const isRuntime = kind === 'runtime';
  const [templates, setTemplates] = useState<Template[]>([]);
  const [resources, setResources] = useState<Resource[]>([]);
  const [draft, setDraft] = useState<Draft>(emptyDraft);
  const [baseline, setBaseline] = useState('');
  const [initialized, setInitialized] = useState(false);
  const [query, setQuery] = useState('');
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const [editor, setEditor] = useState<{ copy?: Template } | null>(null);
  const [details, setDetails] = useState<Template | null>(null);
  const [catalogRevision, setCatalogRevision] = useState(0);
  const attemptStarted = useRef(false);
  const requestPending = useRef(false);
  const handoffKey = initialTemplateId ? `:${encodeURIComponent(initialTemplateId)}` : '';
  const failedAttemptKey = `manager:wizard-resource-attempt:${user?.user_id ?? ''}:${instanceId}:${kind}${handoffKey}`;
  const storageKey = `manager:wizard-resource:${user?.user_id ?? ''}:${instanceId}:${kind}${handoffKey}`;
  const initializedKey = useRef('');
  const draftChanged = initialized && JSON.stringify(draft) !== baseline;
  const dirty = draftChanged;
  const update = (changes: Partial<Draft>) => setDraft(current => ({ ...current, ...changes }));
  const selected = templates.find(item => item.template_id === draft.templateId);
  const currentResource = resources.find(item => item.resource_id === draft.resourceId);

  const state = useAsync(async () => {
    if (!active && initialized) return null;
    if (isRuntime) {
      const [catalog, rows] = await Promise.all([
        collectPages((page, page_size) => ServiceConfigTemplateApi.list({ page, page_size })),
        collectPages((page, page_size) => InstanceServiceResourceApi.listInstanceResources(instanceId, { page, page_size })),
      ]);
      return { catalog: catalog as Template[], rows: rows as Resource[] };
    }
    const [catalog, rows] = await Promise.all([
      collectPages((page, page_size) => AgentTemplateApi.list({ page, page_size })),
      collectPages((page, page_size) => InstanceAgentResourceApi.listInstanceAgentResources(instanceId, { page, page_size })),
    ]);
    return { catalog: catalog as Template[], rows: rows as Resource[] };
  }, [instanceId, kind, revision, active]);

  useEffect(() => {
    if (!state.data) return;
    setTemplates(state.data.catalog); setResources(state.data.rows);
    setCatalogRevision(value => value + 1);
    if (initialized && initializedKey.current === storageKey) return;
    const first = initialWizardResource(state.data.rows, initialTemplateId);
    const next = first ? resourceDraft(first) : emptyDraft();
    if (!first) {
      const preferred = initialTemplateId
        ? state.data.catalog.find(row => row.template_id === initialTemplateId)
        : state.data.catalog.find(row => row.enabled && Boolean(row.data?.deployment_default));
      if (preferred) { next.templateId = preferred.template_id; next.name = preferred.template_name; }
      const priorities = state.data.rows.filter(row => row.enabled && 'priority' in row).map(row => (row as InstanceServiceResource).priority);
      next.priority = priorities.length ? Math.max(...priorities) + 1 : 0;
    }
    setBaseline(JSON.stringify(next));
    try {
      const raw = window.sessionStorage.getItem(storageKey);
      const restored: unknown = raw ? JSON.parse(raw) : null;
      if (restored && typeof restored === 'object' && Object.entries(next).every(([key, value]) => typeof (restored as Record<string, unknown>)[key] === typeof value)) {
        setDraft(Object.fromEntries(Object.keys(next).map(key => [key, (restored as Record<string, unknown>)[key]])) as unknown as Draft);
      } else setDraft(next);
    } catch { setDraft(next); }
    setInitialized(true);
    initializedKey.current = storageKey;
  }, [state.data, initialized, initialTemplateId, storageKey]);

  useEffect(() => {
    if (!initialized) return;
    try {
      if (dirty) window.sessionStorage.setItem(storageKey, JSON.stringify(draft));
      else window.sessionStorage.removeItem(storageKey);
    } catch { /* In-memory draft remains usable if storage is unavailable. */ }
  }, [draft, dirty, initialized, storageKey]);
  useEffect(() => { onBusyChange?.(dirty || Boolean(editor) || saving); }, [dirty, editor, saving, onBusyChange]);
  useEffect(() => () => { onBusyChange?.(false); }, [onBusyChange]);

  function chooseTemplate(id: string) {
    const item = templates.find(row => row.template_id === id);
    update({ templateId: id, name: draft.name || item?.template_name || '' });
  }
  async function inspectTemplate(item: Template) {
    setError('');
    try { setDetails(isRuntime ? await ServiceConfigTemplateApi.get(item.template_id) : await AgentTemplateApi.get(item.template_id)); }
    catch (cause) { setError(errorMessage(cause)); }
  }
  async function copyTemplate(item: Template) {
    setError('');
    try { setEditor({ copy: isRuntime ? await ServiceConfigTemplateApi.get(item.template_id) : await AgentTemplateApi.get(item.template_id) }); setDetails(null); }
    catch (cause) { setError(errorMessage(cause)); }
  }
  function templateSaved(item: Template) {
    setTemplates(current => [item, ...current.filter(row => row.template_id !== item.template_id)]);
    update({ templateId: item.template_id, name: draft.name || item.template_name });
    setEditor(null);
    setDetails(null); setQuery('');
  }

  async function save() {
    if (requestPending.current) return;
    setError('');
    if (!selected?.enabled) { setError(t('clusterWizard.resource.errorChooseTemplate')); return; }
    if (!draft.name.trim()) { setError(isRuntime ? t('clusterWizard.resource.errorBindingName') : t('clusterWizard.resource.errorAgentName')); return; }
    const scopeError = validateMatchExprModel(parseMatchExpr(draft.scope), isRuntime ? undefined : AGENT_RESOURCE_MATCH_FIELDS);
    if (scopeError) { setError(t('clusterWizard.resource.errorScope')); return; }
    if (isRuntime && (!Number.isInteger(draft.priority) || draft.priority < -2147483648 || draft.priority > 2147483647)) {
      setError(t('clusterWizard.resource.errorPriority')); return;
    }
    const unchangedExpiry = !!currentResource && draft.expiresAt === expiryInput(currentResource.expires_at);
    if (draft.expiresAt && !unchangedExpiry && (!Number.isFinite(Date.parse(draft.expiresAt)) || Date.parse(draft.expiresAt) <= Date.now())) {
      setError(t('clusterWizard.resource.errorExpiry')); return;
    }
    requestPending.current = true;
    setSaving(true);
    let savedRow: Resource | undefined = currentResource;
    try {
      const liveRows: Resource[] = isRuntime
        ? await collectPages((page, page_size) => InstanceServiceResourceApi.listInstanceResources(instanceId, { page, page_size }))
        : await collectPages((page, page_size) => InstanceAgentResourceApi.listInstanceAgentResources(instanceId, { page, page_size }));
      if (draft.resourceId) {
        savedRow = liveRows.find(row => row.resource_id === draft.resourceId);
        if (!savedRow) throw new Error(t('clusterWizard.resource.errorDeletedBinding'));
      }
      const expiresAt = resourceExpiryForUpdate(savedRow?.expires_at, draft.expiresAt);
      const attempt = { templateId: draft.templateId, name: draft.name.trim(), scope: draft.scope, enabled: draft.enabled, expiresAt, ...(isRuntime ? { priority: draft.priority } : {}) };
      try { if (window.sessionStorage.getItem(failedAttemptKey) === JSON.stringify(attempt)) attemptStarted.current = true; } catch { /* noop */ }
      if (!savedRow && attemptStarted.current) savedRow = matchingAttemptResource(liveRows, attempt);
      if (isRuntime && draft.enabled && runtimePriorityConflict(liveRows as InstanceServiceResource[], draft.priority, savedRow?.resource_id)) {
        throw new Error(t('clusterWizard.resource.errorPriorityConflict'));
      }
      const common = { ref_template_id: draft.templateId, resource_name: draft.name.trim(), resource_desc: draft.description.trim() || null, match_exprs: [draft.scope], enabled: draft.enabled, expires_at: expiresAt };
      attemptStarted.current = true;
      try { window.sessionStorage.setItem(failedAttemptKey, JSON.stringify(attempt)); } catch { /* noop */ }
      const unchanged = savedRow && savedRow.ref_template_id === common.ref_template_id
        && savedRow.resource_name === common.resource_name && (savedRow.resource_desc ?? null) === common.resource_desc
        && savedRow.enabled === common.enabled && (savedRow.expires_at ?? null) === common.expires_at
        && matchExprToEditorString(savedRow.match_expr) === draft.scope
        && (!isRuntime || ('priority' in savedRow && savedRow.priority === draft.priority));
      if (!unchanged) {
        const preservingScope = savedRow && matchExprToEditorString(savedRow.match_expr) === draft.scope
          ? { ...common, match_exprs: [savedRow.match_expr] } : common;
        const response = isRuntime
          ? savedRow
            ? await InstanceServiceResourceApi.update(instanceId, savedRow.resource_id, serviceResourceUpdateBody(savedRow as InstanceServiceResource, { ...preservingScope, priority: draft.priority }))
            : await InstanceServiceResourceApi.create(instanceId, { ...common, priority: draft.priority })
          : savedRow
            ? await InstanceAgentResourceApi.update(instanceId, savedRow.resource_id, agentResourceUpdateBody(savedRow as InstanceAgentResource, preservingScope))
            : await InstanceAgentResourceApi.create(instanceId, common);
        savedRow = response.items[0];
      }
      if (!savedRow) throw new Error(t('clusterWizard.resource.errorNoSavedRow'));
      const savedDraft = { ...draft, resourceId: savedRow.resource_id };
      setResources(current => [...current.filter(row => row.resource_id !== savedRow!.resource_id), savedRow!]);
      setDraft(savedDraft); setBaseline(JSON.stringify(savedDraft));
      try { window.sessionStorage.removeItem(storageKey); window.sessionStorage.removeItem(failedAttemptKey); } catch { /* noop */ }
      bumpGuideRevision();
      onSaved();
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      requestPending.current = false;
      setSaving(false);
    }
  }

  const filtered = templates.filter(item => `${item.template_name} ${item.template_id}`.toLowerCase().includes(query.trim().toLowerCase()));
  return <div className="wizard-resource-step">
    <div hidden={Boolean(editor || details)}>
      <WizardStepHeading title={isRuntime ? t('clusterWizard.resource.runtimeTitle') : t('clusterWizard.resource.agentTitle')} description={isRuntime ? t('clusterWizard.resource.runtimeDescription') : t('clusterWizard.resource.agentDescription')} />
      {state.loading && !initialized ? <div className="card wizard-resource-empty" role="status">{t('clusterWizard.resource.loading')}</div> : state.error ? <div className="card wizard-resource-empty" role="alert"><p>{state.error}</p><button className="btn" onClick={() => void state.reload()}>{t('clusterWizard.common.reload')}</button></div> : <>
        <section className="card wizard-resource-form"><div className="wizard-resource-section-heading wizard-resource-catalog-heading"><div><h3>{isRuntime ? t('clusterWizard.resource.runtimeTemplate') : t('clusterWizard.resource.agentTemplate')}</h3></div><div className="wizard-resource-catalog-actions"><input className="input" aria-label={t('clusterWizard.resource.searchTemplates')} placeholder={t('clusterWizard.common.searchNameOrId')} value={query} onChange={event => setQuery(event.target.value)} /><button type="button" className="btn" disabled={saving} onClick={() => setEditor({})}>＋ {t('clusterWizard.resource.newTemplate')}</button></div></div>
          <div className="wizard-resource-template-list" role="radiogroup" aria-label={t('clusterWizard.resource.selectTemplate')}>
            {filtered.map(item => <div key={item.template_id} className={`wizard-resource-template ${draft.templateId === item.template_id ? 'is-selected' : ''}`}><label><input type="radio" name={`wizard-${kind}-${instanceId}`} checked={draft.templateId === item.template_id} disabled={saving || !item.enabled} onChange={() => chooseTemplate(item.template_id)} /><span><strong>{item.template_name}</strong>{Boolean(item.data?.deployment_default) && <span className="tag">{t('clusterWizard.common.default')}</span>}{!item.enabled && <span className="tag">{t('clusterWizard.common.disabled')}</span>}<small>{item.description || item.template_id}</small></span></label><div><button type="button" className="btn sm" disabled={saving} onClick={() => void inspectTemplate(item)}>{t('clusterWizard.common.details')}</button><button type="button" className="btn sm" disabled={saving} onClick={() => void copyTemplate(item)}>{t('clusterWizard.common.copyAndCustomize')}</button></div></div>)}
            {!filtered.length && <div className="wizard-resource-empty">{templates.length ? t('clusterWizard.resource.noSearchMatch') : t('clusterWizard.resource.noTemplates')}</div>}
          </div>

          <div className="wizard-resource-section-heading wizard-resource-divider"><div><h3>{t('clusterWizard.resource.usageHeading')}</h3></div></div>
          <div className="wizard-resource-fields"><label><span>{isRuntime ? t('clusterWizard.resource.bindingName') : t('clusterWizard.resource.agentName')} *</span><input className="input" maxLength={128} value={draft.name} disabled={saving} onChange={event => update({ name: event.target.value })} /></label>{isRuntime && <label><span>{t('clusterWizard.resource.priority')} *</span><input className="input" type="number" step="1" value={draft.priority} disabled={saving} onChange={event => update({ priority: Number(event.target.value) })} /><small>{t('clusterWizard.resource.priorityHelp')}</small></label>}<label className="wizard-resource-field-wide"><span>{t('clusterWizard.common.description')}</span><textarea className="input" rows={2} maxLength={512} value={draft.description} disabled={saving} onChange={event => update({ description: event.target.value })} /></label></div>
          <fieldset disabled={saving} className="wizard-resource-scope"><legend>{t('clusterWizard.resource.scope')}</legend><p>{t('clusterWizard.resource.scopeHelp')}</p><MatchExprEditor agentResourceInstanceId={isRuntime ? instanceId : undefined} revision={catalogRevision} value={draft.scope} onChange={scope => update({ scope })} allowedFields={isRuntime ? undefined : AGENT_RESOURCE_MATCH_FIELDS} /></fieldset>
          <details className="wizard-resource-advanced"><summary>{t('clusterWizard.resource.expirySection')}</summary><div className="wizard-resource-fields"><label><span>{t('clusterWizard.resource.expiryBlank')}</span><DateTimePicker className="mt-1 w-full" aria-label={t('clusterWizard.resource.expiryBlank')} value={draft.expiresAt} disabled={saving} onChange={expiresAt => update({ expiresAt })} /></label><label className="wizard-resource-checkbox"><input type="checkbox" checked={draft.enabled} disabled={saving} onChange={event => update({ enabled: event.target.checked })} /><span>{t('clusterWizard.resource.enableBinding')}</span></label></div></details>
          {error && <div className="wizard-resource-error" role="alert">{error}</div>}
          <div className="wizard-resource-actions">
            {onBack ? <button type="button" className="btn" disabled={saving} onClick={onBack}>← {t('clusterWizard.common.previousStep')}</button> : <span />}
            <button type="button" className="btn primary" disabled={saving || !initialized || !selected?.enabled} onClick={() => void save()}>{saving ? t('clusterWizard.common.saving') : isRuntime ? t('clusterWizard.resource.saveAndVerify') : t('clusterWizard.resource.saveAndRuntime')}</button>
          </div>
        </section>
      </>}
    </div>
    {editor && <InlineEditorProvider active={active}>{isRuntime ? <ServiceConfigTemplateModal open template={null} copyFrom={editor.copy as ServiceConfigTemplate | undefined} onClose={() => setEditor(null)} onSaved={item => templateSaved(item)} /> : <AgentTemplateModal open template={null} copyFrom={editor.copy as AgentTemplate | undefined} onClose={() => setEditor(null)} onSaved={item => templateSaved(item)} />}</InlineEditorProvider>}
    {details && <InlineEditorProvider active={active}><EditorPresentationProvider readOnly footer={<><button type="button" className="btn" onClick={() => setDetails(null)}>{t('clusterWizard.resource.backToBinding')}</button><button type="button" className="btn primary" onClick={() => void copyTemplate(details)}>{t('clusterWizard.common.copyAndCustomize')}</button></>}>{isRuntime ? <ServiceConfigTemplateModal open template={details as ServiceConfigTemplate} onClose={() => setDetails(null)} onSaved={() => {}} /> : <AgentTemplateModal open template={details as AgentTemplate} onClose={() => setDetails(null)} onSaved={() => {}} />}</EditorPresentationProvider></InlineEditorProvider>}
  </div>;
}
