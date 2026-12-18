import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../../auth/AuthContext';
import { ApiError, InstanceBindingApi, OrgApi, UserApi, type IamUser, type Org } from '../../services/api';
import { bumpGuideRevision } from '../../stores/guideStore';
import { collectPages } from '../../utils/overview';
import { isValidIdentityId, sanitizeIdentityIdInput } from '../../utils/identityId';
import { admissionKey, admissionTimestamp, grantDraft, hasActiveAdmission, hasAdmissionChanges, localAdmissionTime, sameAdmission, writeAdmissionChanges, writeOrganizationChanges, type AdmissionDraft, type AdmissionKind } from '../../utils/wizardAdmission';
import './WizardAdmissionStep.css';
import { WizardStepHeading } from './WizardStepHeading';

type Editor = { kind: 'user'; value?: IamUser } | { kind: 'org'; value?: Org } | null;
const message = (error: unknown) => error instanceof ApiError ? error.detail : error instanceof Error ? error.message : String(error);
const toggleSet = (values: Set<string>, key: string) => {
  const next = new Set(values);
  next.has(key) ? next.delete(key) : next.add(key);
  return next;
};

export interface WizardAdmissionStepProps {
  instanceId: string;
  active?: boolean;
  revision?: number;
  onSaved: () => void;
  onBack?: () => void;
  onDeferred?: () => void;
  onBusyChange?: (busy: boolean) => void;
}

/** Identity writes are global. Admission changes remain a local draft until this step is saved. */
export function WizardAdmissionStep({ instanceId, active = true, revision: savedRevision = 0, onSaved, onBack, onDeferred, onBusyChange }: WizardAdmissionStepProps) {
  const { t } = useTranslation();
  const { user: signedInUser } = useAuth();
  const [users, setUsers] = useState<IamUser[]>([]);
  const [orgs, setOrgs] = useState<Org[]>([]);
  const [baseline, setBaseline] = useState<AdmissionDraft[]>([]);
  const [draft, setDraft] = useState<AdmissionDraft[]>([]);
  const [loading, setLoading] = useState(true);
  const [loaded, setLoaded] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const [selecting, setSelecting] = useState(false);
  const [tab, setTab] = useState<AdmissionKind>('user');
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState(new Set<string>());
  const [editor, setEditor] = useState<Editor>(null);
  const [expanded, setExpanded] = useState('');
  const [confirmDefer, setConfirmDefer] = useState(false);
  const savingRef = useRef(false);
  const refreshedRequest = useRef('');
  const onBusyRef = useRef(onBusyChange);
  onBusyRef.current = onBusyChange;
  const dirty = hasAdmissionChanges(baseline, draft);
  const currentUser = users.find(user => user.user_id === signedInUser?.user_id && user.status === 'active');
  const currentUserAdded = !!currentUser && draft.some(row => row.kind === 'user' && row.subjectId === currentUser.user_id);
  const usableAdmission = hasActiveAdmission(draft, new Set(users.filter(user => user.status === 'active').map(user => user.user_id)), new Set(orgs.filter(org => org.status === 'active').map(org => org.group_id)));

  // Resource scopes can add admission grants on the server. Re-entering this step
  // refreshes clean settings, while an in-progress identity or admission draft stays mounted.
  useEffect(() => { if (active) setRevision(value => value + 1); }, [active, savedRevision]);
  useEffect(() => {
    if (!active || dirty || busy || editor || selecting) return;
    const request = `${instanceId}:${revision}`;
    if (refreshedRequest.current === request) return;
    let cancelled = false;
    setLoading(true);
    setLoaded(false);
    setError('');
    void Promise.all([
      collectPages((page, page_size) => UserApi.list({ page, page_size })),
      collectPages((page, page_size) => OrgApi.list({ page, page_size })),
      InstanceBindingApi.listUsers(instanceId), InstanceBindingApi.listOrgs(instanceId),
    ]).then(([allUsers, allOrgs, userGrants, orgGrants]) => {
      if (cancelled) return;
      const rows = [...userGrants.items.map(row => grantDraft(row, 'user')), ...orgGrants.items.map(row => grantDraft(row, 'org'))];
      setUsers(allUsers); setOrgs(allOrgs); setBaseline(rows); setDraft(rows);
      setLoaded(true);
      refreshedRequest.current = request;
      setSelecting(false); setEditor(null); setSelected(new Set());
    }).catch(cause => { if (!cancelled) { refreshedRequest.current = request; setError(message(cause)); } })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [instanceId, active, revision, dirty, busy, editor, selecting]);

  useEffect(() => {
    // The shell uses this flag for a leave-page confirmation; step panels stay mounted.
    const editingIdentity = editor?.kind === 'org' || (editor?.kind === 'user' && !editor.value);
    onBusyRef.current?.(busy || editingIdentity || selecting || dirty);
  }, [busy, editor, selecting, dirty]);
  useEffect(() => () => onBusyRef.current?.(false), []);

  const upsertUser = (user: IamUser) => setUsers(rows => [...rows.filter(row => row.user_id !== user.user_id), user]);
  const upsertOrg = (org: Org) => setOrgs(rows => [...rows.filter(row => row.group_id !== org.group_id), org]);
  const label = (row: Pick<AdmissionDraft, 'kind' | 'subjectId'>) => row.kind === 'user'
    ? users.find(user => user.user_id === row.subjectId)?.display_name || row.subjectId
    : orgs.find(org => org.group_id === row.subjectId)?.display_name || row.subjectId;
  const update = (key: string, patch: Partial<AdmissionDraft>) => { setError(''); setDraft(rows => rows.map(row => admissionKey(row) === key ? { ...row, ...patch } : row)); };
  const save = async () => {
    if (savingRef.current || loading || !loaded) return;
    if (!usableAdmission) {
      setError(t('clusterWizard.admission.errorNeedAllowRule')); return;
    }
    for (const row of draft) {
      const previous = baseline.find(item => admissionKey(item) === admissionKey(row));
      if (previous && sameAdmission(previous, row)) continue;
      if (row.expires_at && (!Number.isFinite(admissionTimestamp(row.expires_at)) || admissionTimestamp(row.expires_at) <= Date.now())) {
        setError(t('clusterWizard.admission.errorFutureExpiryPrefix') + label(row)); return;
      }
    }
    savingRef.current = true; setBusy(true); setError('');
    try {
      const result = await writeAdmissionChanges(baseline, draft, {
        bind: (kind, id, options) => kind === 'user' ? InstanceBindingApi.bindUsers(instanceId, [id], options) : InstanceBindingApi.bindOrgs(instanceId, [id], options),
        update: (kind, id, options) => kind === 'user' ? InstanceBindingApi.updateUserGrant(instanceId, id, options) : InstanceBindingApi.updateOrgGrant(instanceId, id, options),
        remove: (kind, id) => kind === 'user' ? InstanceBindingApi.unbindUsers(instanceId, [id]) : InstanceBindingApi.unbindOrgs(instanceId, [id]),
      });
      setBaseline(result.saved);
      bumpGuideRevision();
      if (result.errors.length) {
        setError(t('clusterWizard.admission.errorPartialSavePrefix') + result.errors.map(item => `${label(item.row)}: ${message(item.error)}`).join('; '));
        return;
      }
      onSaved();
    } catch (cause) { setError(message(cause)); }
    finally { savingRef.current = false; setBusy(false); }
  };

  const selectionRows = tab === 'user'
    ? users.map(user => ({ id: user.user_id, title: user.display_name, sub: user.username || user.user_id, disabled: user.status !== 'active' }))
    : orgs.map(org => ({ id: org.group_id, title: org.display_name, sub: org.group_id, disabled: org.status !== 'active' }));
  const keyword = search.trim().toLowerCase();
  const visibleRows = selectionRows.filter(row => `${row.title} ${row.sub} ${row.id}`.toLowerCase().includes(keyword));
  const closeEditor = () => setEditor(null);

  const heading = <WizardStepHeading title={t('clusterWizard.admission.title')} description={t('clusterWizard.admission.description')} />;

  if (loading) return <>{heading}<section className="card wizard-identity"><p role="status">{t('clusterWizard.admission.loading')}</p></section></>;

  return <>
    {!editor && !selecting && heading}
    <section className="card wizard-identity" aria-label={t('clusterWizard.admission.ariaLabel')}>
    {editor?.kind === 'user' ? <InlineUserEditor user={editor.value} onCancel={closeEditor} onBusy={setBusy} onSaved={user => {
      upsertUser(user); if (!editor.value) setSelected(values => new Set(values).add(admissionKey({ kind: 'user', subjectId: user.user_id })));
      setEditor(null);
    }} /> : editor?.kind === 'org' ? <InlineOrgEditor org={editor.value} users={users} onUserSaved={upsertUser} onOrgCreated={upsertOrg} onCancel={closeEditor} onBusy={setBusy} onSaved={org => {
      upsertOrg(org); if (!editor.value) setSelected(values => new Set(values).add(admissionKey({ kind: 'org', subjectId: org.group_id })));
      setEditor(null);
    }} /> : selecting ? <>
      <EditorHeading title={t('clusterWizard.common.chooseUsersOrOrgs')} description={t('clusterWizard.admission.chooseDescription')} />
      <div className="wizard-identity__toolbar">
        <div className="tabs-bar" role="tablist" aria-label={t('clusterWizard.admission.identityType')}>
          {(['user', 'org'] as const).map(kind => <button key={kind} type="button" role="tab" aria-selected={tab === kind} className={`tab ${tab === kind ? 'active' : ''}`} onClick={() => { setTab(kind); setSearch(''); }}>{kind === 'user' ? t('clusterWizard.common.usersTab') : t('clusterWizard.common.orgsTab')}</button>)}
        </div>
        <div className="wizard-identity__catalog-actions"><input className="input" value={search} onChange={event => setSearch(event.target.value)} aria-label={t('clusterWizard.admission.searchUsersOrOrgs')} placeholder={t('clusterWizard.common.searchNameOrId')} /><button type="button" className="btn sm" onClick={() => setEditor(tab === 'user' ? { kind: 'user' } : { kind: 'org' })}>+ {tab === 'user' ? t('clusterWizard.common.newUser') : t('clusterWizard.common.newOrganization')}</button></div>
      </div>
      <div className="wizard-identity__catalog">
        {!visibleRows.length && <p className="text-muted">{t('clusterWizard.admission.noMatchingIdentities')}</p>}
        {visibleRows.map(row => {
          const key = admissionKey({ kind: tab, subjectId: row.id });
          const existing = draft.some(item => admissionKey(item) === key);
          return <label className="wizard-identity__choice" key={key}>
            <input type="checkbox" checked={existing || selected.has(key)} disabled={row.disabled || existing} onChange={() => setSelected(values => toggleSet(values, key))} />
            <span><strong>{row.title || row.id}</strong><small className="mono">{row.sub}</small></span>
            <small className="text-muted">{row.disabled ? t('clusterWizard.common.disabled') : existing ? t('clusterWizard.common.added') : ''}</small>
          </label>;
        })}
      </div>
      <p className="wizard-identity__note">{t('clusterWizard.admission.newIdentityNote')}</p>
      <div className="wizard-identity__footer"><button type="button" className="btn" onClick={() => setSelecting(false)}>{t('clusterWizard.common.backToAdmission')}</button><button type="button" className="btn primary" onClick={() => {
        setDraft(rows => {
          const keys = new Set(rows.map(admissionKey));
          const additions: AdmissionDraft[] = [];
          for (const key of selected) {
            const [kind, subjectId] = JSON.parse(key) as [AdmissionKind, string];
            const active = kind === 'user' ? users.some(user => user.user_id === subjectId && user.status === 'active') : orgs.some(org => org.group_id === subjectId && org.status === 'active');
            if (!keys.has(key) && active) additions.push({ kind, subjectId, login_policy: 'allow', enabled: true, expires_at: null });
          }
          return [...rows, ...additions];
        }); setSelected(new Set()); setSelecting(false); setError('');
      }}>{t('clusterWizard.admission.addToList')} {selected.size > 0 ? `(${selected.size})` : ''}</button></div>
    </> : <>
      <div className="wizard-identity__toolbar"><strong>{t('clusterWizard.admission.identitiesHeading')} · {draft.length}{dirty && <span className="tag ml-2">{t('clusterWizard.common.unsavedChanges')}</span>}</strong><div className="wizard-identity__row-actions">{currentUser && !currentUserAdded && <button type="button" className="btn sm" disabled={busy || !loaded} onClick={() => { setDraft(rows => [...rows, { kind: 'user', subjectId: currentUser.user_id, login_policy: 'allow', enabled: true, expires_at: null }]); setError(''); }}>{t('clusterWizard.admission.addMyAccount')}</button>}<button type="button" className="btn primary sm" disabled={busy || !loaded} onClick={() => { setSelecting(true); setSelected(new Set()); }}>+ {t('clusterWizard.common.chooseUsersOrOrgs')}</button></div></div>
      {error && <div role="alert" className="wizard-identity__error">{error}{!loaded && <button type="button" className="btn sm" onClick={() => setRevision(value => value + 1)}>{t('clusterWizard.common.reload')}</button>}</div>}
      {!draft.length ? <div className="wizard-identity__empty">{t('clusterWizard.admission.emptyList')}</div> : <div className="wizard-identity__rows">{draft.map(row => {
        const key = admissionKey(row);
        const user = row.kind === 'user' ? users.find(item => item.user_id === row.subjectId) : undefined;
        const org = row.kind === 'org' ? orgs.find(item => item.group_id === row.subjectId) : undefined;
        const identityDisabled = row.kind === 'user' ? user?.status !== 'active' : org?.status !== 'active';
        const expired = !!row.expires_at && admissionTimestamp(row.expires_at) <= Date.now();
        return <article className="wizard-identity__grant" key={key}>
          <div className="wizard-identity__grant-heading"><div><strong>{label(row)}</strong><span className="tag">{row.kind === 'user' ? t('clusterWizard.common.userTag') : t('clusterWizard.common.orgTag')}</span><small className="mono text-muted">{row.subjectId}</small></div><div className="wizard-identity__row-actions">
            <span className={`tag ${row.login_policy === 'deny' ? 'danger' : ''}`}>{!row.enabled ? t('clusterWizard.admission.ruleDisabled') : expired ? t('clusterWizard.admission.expired') : row.login_policy === 'deny' ? t('clusterWizard.admission.denySignIn') : t('clusterWizard.admission.allowSignIn')}</span>
            <button type="button" className="btn sm" disabled={busy} aria-expanded={expanded === key} onClick={() => setExpanded(expanded === key ? '' : key)}>{t('clusterWizard.admission.admissionSettings')}</button>
            <button type="button" className="btn sm" disabled={busy || (!user && !org)} onClick={() => setEditor(row.kind === 'user' ? { kind: 'user', value: user } : { kind: 'org', value: org })}>{row.kind === 'user' ? t('clusterWizard.admission.userDetails') : t('clusterWizard.admission.membersAndDetails')}</button>
            <button type="button" className="btn ghost sm text-danger" disabled={busy} onClick={() => { setDraft(rows => rows.filter(item => admissionKey(item) !== key)); setError(''); }}>{t('clusterWizard.common.remove')}</button>
          </div></div>
          {identityDisabled && <p className="wizard-identity__note">{t('clusterWizard.admission.identityUnavailableNote')}</p>}
          {expanded === key && <div className="wizard-identity__settings">
            <label className="label">{t('clusterWizard.admission.signInPolicy')}<select className="select" value={row.login_policy} disabled={busy} onChange={event => update(key, { login_policy: event.target.value === 'deny' ? 'deny' : 'allow' })}><option value="allow">{t('clusterWizard.admission.allowSignIn')}</option><option value="deny">{t('clusterWizard.admission.denySignIn')}</option></select></label>
            <label className="label">{t('clusterWizard.admission.expiresAtBlank')}<input className="input" type="datetime-local" value={localAdmissionTime(row.expires_at)} disabled={busy} onChange={event => update(key, { expires_at: event.target.value ? new Date(event.target.value).toISOString() : null })} /></label>
            <label className="wizard-identity__check"><input type="checkbox" checked={row.enabled} disabled={busy} onChange={event => update(key, { enabled: event.target.checked })} />{t('clusterWizard.admission.enableRule')}</label>
          </div>}
        </article>;
      })}</div>}
      {!usableAdmission && loaded && <div className="wizard-identity__notice">{t('clusterWizard.admission.noAllowRuleNotice')}</div>}
      {confirmDefer && <div className="wizard-identity__notice" role="alert"><span>{t('clusterWizard.admission.deferWarning')}</span><button type="button" className="btn sm" onClick={() => setConfirmDefer(false)}>{t('clusterWizard.admission.keepConfiguring')}</button><button type="button" className="btn sm" onClick={() => { setConfirmDefer(false); onDeferred?.(); }}>{t('clusterWizard.admission.confirmDefer')}</button></div>}
      <div className="wizard-identity__footer">
        {onBack ? <button type="button" className="btn" disabled={busy} onClick={onBack}>← {t('clusterWizard.common.previousStep')}</button> : <span />}
        <div className="wizard-identity__row-actions">{onDeferred && <button type="button" className="btn" disabled={busy || !loaded} onClick={() => setConfirmDefer(true)}>{t('clusterWizard.admission.configureLater')}</button>}<button type="button" className="btn primary" disabled={busy || !loaded} onClick={() => void save()}>{busy ? t('clusterWizard.common.saving') : t('clusterWizard.admission.saveAndAgents')}</button></div>
      </div>
    </>}
    </section>
  </>;
}

function EditorHeading({ title, description }: { title: string; description?: string }) {
  return <header className="wizard-identity__heading"><h2>{title}</h2>{description && <p>{description}</p>}</header>;
}

function CancelChanges({ dirty, busy, onCancel, children }: { dirty: boolean; busy: boolean; onCancel: () => void; children: ReactNode }) {
  const { t } = useTranslation();
  const [confirm, setConfirm] = useState(false);
  return <>
    {confirm && <div className="wizard-identity__error" role="alert"><span>{t('clusterWizard.admission.discardUnsavedConfirm')}</span><button type="button" className="btn sm" onClick={() => setConfirm(false)}>{t('clusterWizard.common.keepEditing')}</button><button type="button" className="btn sm danger" onClick={onCancel}>{t('clusterWizard.common.discardEdits')}</button></div>}
    <div className="wizard-identity__footer"><button type="button" className="btn" disabled={busy} onClick={() => dirty ? setConfirm(true) : onCancel()}>{t('clusterWizard.common.cancelAndReturn')}</button>{children}</div>
  </>;
}

function InlineUserEditor({ user, onSaved, onCancel, onBusy }: { user?: IamUser; onSaved: (user: IamUser) => void; onCancel: () => void; onBusy: (value: boolean) => void }) {
  if (user) return <UserDetails user={user} onBack={onCancel} />;
  return <CreateUserForm onSaved={onSaved} onCancel={onCancel} onBusy={onBusy} />;
}

function UserDetails({ user, onBack }: { user: IamUser; onBack: () => void }) {
  const { t } = useTranslation();
  return <div className="wizard-identity__editor">
    <EditorHeading title={t('clusterWizard.admission.userDetails')} description={t('clusterWizard.admission.userDetailsDescription')} />
    <dl className="wizard-identity__details">
      <div><dt>{t('clusterWizard.common.username')}</dt><dd className="mono">{user.username || user.user_id}</dd></div>
      <div><dt>{t('clusterWizard.common.displayName')}</dt><dd>{user.display_name || '—'}</dd></div>
      <div><dt>{t('clusterWizard.admission.userId')}</dt><dd className="mono">{user.user_id}</dd></div>
      <div><dt>{t('clusterWizard.admission.accountStatus')}</dt><dd>{user.status === 'active' ? t('clusterWizard.common.active') : t('clusterWizard.common.accountDisabled')}</dd></div>
      <div><dt>{t('clusterWizard.admission.identitySource')}</dt><dd>{user.identity_provider === 'federated' ? t('clusterWizard.admission.federatedIdentity') : user.identity_provider && user.identity_provider !== 'local' ? user.identity_provider : t('clusterWizard.admission.localAccount')}</dd></div>
    </dl>
    <div className="wizard-identity__footer"><button type="button" className="btn" onClick={onBack}>{t('clusterWizard.common.backToAdmission')}</button></div>
  </div>;
}

function CreateUserForm({ onSaved, onCancel, onBusy }: { onSaved: (user: IamUser) => void; onCancel: () => void; onBusy: (value: boolean) => void }) {
  const { t } = useTranslation();
  const [username, setUsername] = useState('');
  const [name, setName] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const dirty = !!username || !!name || !!password;
  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending.current) return;
    if (!name.trim() || !isValidIdentityId(username) || !password) {
      setError(t('clusterWizard.admission.errorCreateUser')); return;
    }
    pending.current = true; setBusy(true); onBusy(true); setError('');
    try {
      const saved = await UserApi.create({ username: username.trim(), display_name: name.trim(), password });
      bumpGuideRevision(); onSaved(saved);
    } catch (cause) { setError(message(cause)); }
    finally { pending.current = false; setBusy(false); onBusy(false); }
  };
  return <form className="wizard-identity__editor" onSubmit={event => void save(event)}>
    <EditorHeading title={t('clusterWizard.admission.createUserTitle')} description={t('clusterWizard.admission.createUserDescription')} />
    <fieldset disabled={busy} className="wizard-identity__fieldset">
      <div className="wizard-identity__form-grid">
        <label className="label">{t('clusterWizard.common.username')} *<input className="input mono" value={username} required maxLength={64} autoComplete="off" onChange={event => setUsername(sanitizeIdentityIdInput(event.target.value))} /><small className="wizard-field-help">{t('clusterWizard.common.identityIdHelp')}</small></label>
        <label className="label">{t('clusterWizard.common.displayName')} *<input className="input" required maxLength={128} value={name} onChange={event => setName(event.target.value)} /></label>
        <label className="label">{t('clusterWizard.admission.initialPassword')} *<input className="input" type="password" required maxLength={256} value={password} autoComplete="new-password" onChange={event => setPassword(event.target.value)} /></label>
      </div>
    </fieldset>
    {error && <div className="wizard-identity__error" role="alert">{error}</div>}
    <CancelChanges dirty={dirty} busy={busy} onCancel={onCancel}><button type="submit" className="btn primary" disabled={busy}>{busy ? t('clusterWizard.common.saving') : t('clusterWizard.admission.saveUserAndReturn')}</button></CancelChanges>
  </form>;
}

function InlineOrgEditor({ org, users, onSaved, onCancel, onBusy, onUserSaved, onOrgCreated }: {
  org?: Org; users: IamUser[]; onSaved: (org: Org) => void; onCancel: () => void; onBusy: (busy: boolean) => void;
  onUserSaved: (user: IamUser) => void; onOrgCreated: (org: Org) => void;
}) {
  const { t } = useTranslation();
  const [savedOrg, setSavedOrg] = useState<Org | undefined>(org);
  const [groupId, setGroupId] = useState(org?.group_id || '');
  const [name, setName] = useState(org?.display_name || '');
  const [members, setMembers] = useState(new Set<string>());
  const [savedMembers, setSavedMembers] = useState(new Set<string>());
  const [section, setSection] = useState<'basic' | 'members'>('basic');
  const [adding, setAdding] = useState(false);
  const [newUser, setNewUser] = useState(false);
  const [search, setSearch] = useState('');
  const [loading, setLoading] = useState(!!org);
  const [loadError, setLoadError] = useState('');
  const [revision, setRevision] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  useEffect(() => {
    if (!org) return;
    let cancelled = false;
    setLoading(true); setLoadError('');
    void OrgApi.listMembers(org.group_id).then(result => {
      if (!cancelled) { const ids = new Set(result.users.map(user => user.user_id)); setMembers(ids); setSavedMembers(ids); }
    }).catch(cause => { if (!cancelled) setLoadError(message(cause)); }).finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [org, revision]);
  const dirty = name !== (savedOrg?.display_name || '') || (!savedOrg && !!groupId) || members.size !== savedMembers.size || [...members].some(id => !savedMembers.has(id));
  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending.current || loading || loadError) return;
    if (!name.trim() || (!savedOrg && groupId.trim() && !isValidIdentityId(groupId))) { setError(t('clusterWizard.admission.errorOrgName')); setSection('basic'); return; }
    pending.current = true; setBusy(true); onBusy(true); setError('');
    try {
      const result = await writeOrganizationChanges(savedOrg, { display_name: name.trim(), ...(groupId.trim() ? { group_id: groupId.trim() } : {}) }, [...savedMembers], [...members], {
        create: OrgApi.create,
        update: OrgApi.update,
        addMember: (id, userId) => OrgApi.addMembers(id, [userId]),
        removeMember: OrgApi.removeMember,
      });
      if (result.organization) { setSavedOrg(result.organization); setGroupId(result.organization.group_id); onOrgCreated(result.organization); }
      setSavedMembers(new Set(result.memberIds));
      if (result.error) throw result.error;
      if (!result.organization) throw new Error(t('clusterWizard.admission.errorOrgNotSaved'));
      bumpGuideRevision(); onSaved(result.organization);
    } catch (cause) {
      setError(t('clusterWizard.admission.errorOrgPartialPrefix') + message(cause));
    } finally { pending.current = false; setBusy(false); onBusy(false); }
  };
  if (newUser) return <InlineUserEditor onBusy={onBusy} onCancel={() => setNewUser(false)} onSaved={user => { onUserSaved(user); setMembers(values => new Set(values).add(user.user_id)); setNewUser(false); }} />;
  const candidates = users.filter(user => `${user.display_name} ${user.username || ''} ${user.user_id}`.toLowerCase().includes(search.trim().toLowerCase()));
  return <form className="wizard-identity__editor" onSubmit={event => void save(event)}>
    <EditorHeading title={org ? t('clusterWizard.admission.orgMembersTitle') : t('clusterWizard.admission.createOrgTitle')} description={t('clusterWizard.admission.orgEditorDescription')} />
    <div className="wizard-identity__notice">{t('clusterWizard.admission.membershipWarning')}</div>
    <div className="tabs-bar" role="tablist" aria-label={t('clusterWizard.admission.orgEditorSections')}>
      <button type="button" className={`tab ${section === 'basic' ? 'active' : ''}`} role="tab" aria-selected={section === 'basic'} onClick={() => setSection('basic')}>{t('clusterWizard.admission.basicDetails')}</button>
      <button type="button" className={`tab ${section === 'members' ? 'active' : ''}`} role="tab" aria-selected={section === 'members'} onClick={() => setSection('members')}>{t('clusterWizard.admission.members')} · {members.size}</button>
    </div>
    {loadError && <div role="alert" className="wizard-identity__error">{loadError}<button type="button" className="btn sm" onClick={() => setRevision(value => value + 1)}>{t('clusterWizard.admission.retryMembers')}</button></div>}
    <fieldset className="wizard-identity__fieldset" disabled={busy || loading || !!loadError}>
      {section === 'basic' ? <div className="wizard-identity__form-grid">
        <label className="label">{t('clusterWizard.admission.orgId')}<input className="input mono" maxLength={64} disabled={!!savedOrg} value={groupId} onChange={event => setGroupId(sanitizeIdentityIdInput(event.target.value))} placeholder={t('clusterWizard.admission.orgIdAutoPlaceholder')} /><small className="wizard-field-help">{savedOrg ? t('clusterWizard.admission.orgIdImmutable') : t('clusterWizard.common.identityIdHelp')}</small></label>
        <label className="label">{t('clusterWizard.admission.orgName')} *<input className="input" maxLength={128} required value={name} onChange={event => setName(event.target.value)} /></label>
      </div> : <>
        <div className="wizard-identity__toolbar"><span className="text-muted text-sm">{t('clusterWizard.admission.membersInherit')}</span><div className="wizard-identity__row-actions"><button type="button" className="btn sm" onClick={() => setAdding(value => !value)}>{adding ? t('clusterWizard.admission.closeUserSelector') : '+ ' + t('clusterWizard.admission.addExistingUsers')}</button><div className="wizard-identity__catalog-actions">{adding && <input className="input" aria-label={t('clusterWizard.admission.searchMembers')} placeholder={t('clusterWizard.admission.searchMemberPlaceholder')} value={search} onChange={event => setSearch(event.target.value)} />}<button type="button" className="btn sm" onClick={() => setNewUser(true)}>+ {t('clusterWizard.common.newUser')}</button></div></div></div>
        {loading ? <p role="status">{t('clusterWizard.admission.loadingMembers')}</p> : <>
          {adding && <><div className="wizard-identity__catalog">{candidates.map(user => <label className="wizard-identity__choice" key={user.user_id}><input type="checkbox" disabled={user.status !== 'active' && !members.has(user.user_id)} checked={members.has(user.user_id)} onChange={() => setMembers(values => toggleSet(values, user.user_id))} /><span><strong>{user.display_name || user.user_id}</strong><small className="mono">{user.username || user.user_id}</small></span>{user.status !== 'active' && <small>{t('clusterWizard.common.disabled')}</small>}</label>)}{!candidates.length && <p className="text-muted">{t('clusterWizard.admission.noMatchingUsers')}</p>}</div></>}
          {!members.size && <div className="wizard-identity__empty">{t('clusterWizard.admission.noMembersYet')}</div>}
          {[...members].map(id => { const user = users.find(item => item.user_id === id); return <div className="wizard-identity__member" key={id}><span>{user?.display_name || id}<small className="mono text-muted">{user?.username || id}</small></span><button type="button" className="btn ghost sm text-danger" onClick={() => setMembers(values => { const next = new Set(values); next.delete(id); return next; })}>{t('clusterWizard.admission.removeMember')}</button></div>; })}
        </>}
      </>}
    </fieldset>
    {error && <div className="wizard-identity__error" role="alert">{error}</div>}
    <CancelChanges dirty={dirty} busy={busy} onCancel={onCancel}><button type="submit" className="btn primary" disabled={busy || loading || !!loadError}>{busy ? t('clusterWizard.common.saving') : t('clusterWizard.admission.saveOrgAndReturn')}</button></CancelChanges>
  </form>;
}
