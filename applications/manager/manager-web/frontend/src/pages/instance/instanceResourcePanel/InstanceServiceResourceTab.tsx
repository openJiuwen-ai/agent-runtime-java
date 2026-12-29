import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Modal, ModalCancelButton } from '../../../components/Modal';
import { MatchExprEditor } from '../../../components/MatchExprEditor';
import { ClusterTemplatePicker } from './ClusterTemplatePicker';
import { useAsync } from '../../../hooks/useAsync';
import { useFormDirty } from '../../../hooks/useFormDirty';
import {
  ApiError,
  InstanceServiceResource,
  ServiceConfigTemplateApi,
  InstanceServiceResourceApi,
} from '../../../services/api';
import { toast } from '../../../stores/uiStore';
import { bumpGuideRevision } from '../../../stores/guideStore';
import {
  matchExprToEditorString,
  parseMatchExpr,
  validateMatchExprModel,
} from '../../../utils/matchExpr';
import { formatTime } from '../../../utils/format';
import { Empty } from '../../../components/Empty';
import { Pagination } from '../../../components/Pagination';
import { ConfirmDialog } from '../../../components/ConfirmDialog';
import { Switch } from '../../../components/Switch';
import { LimitedTextInput } from '../../../components/LimitedTextInput';
import { ListSearchInput } from '../../../components/ListSearchInput';
import { useListSearch } from '../../../hooks/useListSearch';
import { useGuideAutoOpen } from '../../../hooks/useGuideAutoOpen';
import { TableColumnFilter } from '../../../components/TableColumnFilter';
import {
  TableColumnSort,
  type ColumnSortValue,
} from '../../../components/TableColumnSort';
import { HintTooltip } from '../../../components/HintTooltip';
import { useRouter } from '../../../router';
import { useAuth } from '../../../auth/AuthContext';
import { collectPages } from '../../../utils/overview';
import { runtimeCatalogPath } from '../../../utils/runtimeResourceNavigation';
import { ClusterContentHeading } from '../ClusterContentHeading';
import { DateTimePicker } from '../../../components/DateTimePicker';
import { toDatetimeLocalValue } from '../../../utils/datetimeLocal';
import { serviceResourceUpdateBody, resourceExpiryForUpdate } from '../../../utils/instanceResourceUpdate';
import { INT32_MAX, INT32_MIN, isInt32 } from '../../../utils/intBounds';
import {
  applyRuntimeTemplateChoice, consumeRuntimeBindingAction, emptyRuntimeBindingDraft,
  readRuntimeBindingDraft, runtimeBindingDraftKey, writeRuntimeBindingDraft, type RuntimeBindingDraft,
} from '../../../utils/runtimeBindingDraft';
import {
  isValidOptionalResourceId,
  RESOURCE_ID_MAX_LENGTH,
  sanitizeResourceIdInput,
} from '../../../utils/resourceId';

interface Props {
  instanceId: string;
}

type SortField =
  | 'resource_name'
  | 'template_name'
  | 'priority'
  | 'granted_by'
  | 'expires_at'
  | 'enabled'
  | 'updated_at';

/** 缺省与「默认排序」都是优先级升序，和列表接口一致。 */
const DEFAULT_SORT_FIELD: SortField = 'priority';

/** Align with instance_service_resource ColumnDefinition length. */
const FIELD_MAX_LENGTH = {
  resource_id: RESOURCE_ID_MAX_LENGTH,
  resource_name: 128,
  resource_desc: 512,
} as const;

function clipField(value: string, max: number): string {
  return value.slice(0, max);
}

function FieldLabel({ children, required }: { children: ReactNode; required?: boolean }) {
  return (
    <span className="text-sm font-medium">
      {children}
      {required ? <span className="text-danger ml-0.5" aria-hidden="true">*</span> : null}
    </span>
  );
}

function summarizeMatchExpr(expr: InstanceServiceResource['match_expr'], allLabel: string): string {
  const text = matchExprToEditorString(expr);
  return text || allLabel;
}

export function InstanceServiceResourceTab({ instanceId }: Props) {
  const { t } = useTranslation();
  const { navigate, path, params } = useRouter();
  const { user } = useAuth();
  const handoffKey = runtimeBindingDraftKey(user?.user_id || '', instanceId);
  const requestedTemplate = params.get('runtimeTemplate');
  const requestCreate = params.get('create') === '1';
  const [restoredDraftKey, setRestoredDraftKey] = useState<string | null>(null);
  const draftSaveWarned = useRef(false);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const { searchInput, setSearchInput, searchQuery } = useListSearch();
  const [enabledFilter, setEnabledFilter] = useState<string>('');
  const [sortBy, setSortBy] = useState<SortField>(DEFAULT_SORT_FIELD);
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');

  const sortOptions = useMemo(
    () => [
      { value: 'asc' as const, label: t('common.sortAsc') },
      { value: 'desc' as const, label: t('common.sortDesc') },
      { value: '' as const, label: t('common.sortDefault') },
    ],
    [t],
  );

  const handleSortChange = (field: SortField, value: ColumnSortValue) => {
    if (value === '') {
      setSortBy(DEFAULT_SORT_FIELD);
      setSortOrder('asc');
    } else {
      setSortBy(field);
      setSortOrder(value);
    }
    setPage(1);
  };

  const { data: rosterData, loading, error: rosterError, reload } = useAsync(
    () =>
      InstanceServiceResourceApi.listInstanceResources(instanceId, {
        page,
        page_size: pageSize,
        search: searchQuery || undefined,
        enabled: enabledFilter === '' ? undefined : enabledFilter === 'true',
        sort_by: sortBy,
        sort_order: sortOrder,
      }),
    [instanceId, page, pageSize, searchQuery, enabledFilter, sortBy, sortOrder],
  );
  const catalogState = useAsync(
    () => collectPages((page, page_size) => ServiceConfigTemplateApi.list({ page, page_size })),
    [],
  );
  const items = rosterData?.items ?? [];
  const catalog = catalogState.data ?? [];
  const templateNameById = useMemo(() => {
    const map = new Map<string, string>();
    for (const item of catalog) {
      map.set(item.template_id, item.template_name);
    }
    return map;
  }, [catalog]);

  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [showAdd, setShowAdd] = useState(false);

  useEffect(() => {
    if (requestCreate || requestedTemplate) setShowAdd(true);
  }, [requestCreate, requestedTemplate]);

  // An ordinary catalog return resumes the saved binding even without a selection.
  useEffect(() => {
    try {
      if (readRuntimeBindingDraft(window.sessionStorage, handoffKey)) setShowAdd(true);
    } catch { /* Storage may be disabled. */ }
  }, [handoffKey]);

  /** 引导跳转：其他页面点「未配置 运行时」跳过来时自动打开添加运行时弹框 */
  useGuideAutoOpen('serviceResourceAdd', () => setShowAdd(true));
  const [delTarget, setDelTarget] = useState<InstanceServiceResource | null>(null);
  const [confirmBatchDelete, setConfirmBatchDelete] = useState(false);
  const [addTemplateId, setAddTemplateId] = useState('');
  const [addResourceId, setAddResourceId] = useState('');
  const [addResourceName, setAddResourceName] = useState('');
  const [addResourceDesc, setAddResourceDesc] = useState('');
  const [addPriority, setAddPriority] = useState(0);
  const [addMatchExpr, setAddMatchExpr] = useState('');
  const [addExpiresAt, setAddExpiresAt] = useState('');
  const [editing, setEditing] = useState<InstanceServiceResource | null>(null);
  const [editTemplateId, setEditTemplateId] = useState('');
  const [editResourceName, setEditResourceName] = useState('');
  const [editResourceDesc, setEditResourceDesc] = useState('');
  const [editPriority, setEditPriority] = useState(0);
  const [matchExpr, setMatchExpr] = useState('');
  const [editExpiresAt, setEditExpiresAt] = useState('');
  const [busy, setBusy] = useState(false);
  const { markClean: markAddClean, isDirty: isAddDirty } = useFormDirty(showAdd);
  const { markClean: markEditClean, isDirty: isEditDirty } = useFormDirty(!!editing);

  const addDraft = {
    addTemplateId,
    addResourceId,
    addResourceName,
    addResourceDesc,
    addPriority,
    addMatchExpr,
    addExpiresAt,
  };
  const editDraft = {
    editTemplateId,
    editResourceName,
    editResourceDesc,
    editPriority,
    matchExpr,
    editExpiresAt,
  };

  useEffect(() => {
    setChecked(new Set());
    setPage(1);
  }, [instanceId]);

  useEffect(() => {
    setPage(1);
  }, [searchQuery]);

  useEffect(() => {
    if (!showAdd) { setRestoredDraftKey(null); return; }
    draftSaveWarned.current = false;
    let draft = { ...emptyRuntimeBindingDraft };
    try { draft = readRuntimeBindingDraft(window.sessionStorage, handoffKey) || draft; } catch { /* Storage may be disabled. */ }
    const priority = draft.addPriority === null ? NaN : draft.addPriority;
    markAddClean({ ...draft, addPriority: priority });
    setAddTemplateId(draft.addTemplateId);
    setAddResourceId(draft.addResourceId);
    setAddResourceName(draft.addResourceName);
    setAddResourceDesc(draft.addResourceDesc);
    setAddPriority(priority);
    setAddMatchExpr(draft.addMatchExpr);
    setAddExpiresAt(draft.addExpiresAt);
    setRestoredDraftKey(handoffKey);
  }, [showAdd, markAddClean, handoffKey]);

  const persistAddDraft = useCallback((draft: RuntimeBindingDraft) => {
    try {
      if (writeRuntimeBindingDraft(window.sessionStorage, handoffKey, draft)) return true;
    } catch { /* Browser storage access itself can be disabled. */ }
    if (!draftSaveWarned.current) {
      draftSaveWarned.current = true;
      toast('warn', t('redesign.draftUnavailable'));
    }
    return false;
  }, [handoffKey, t]);

  // Persist only after restoration for this exact account/cluster. Handle an
  // asynchronous directory choice in the same write to prevent an older form
  // snapshot from undoing the selected template during its render transition.
  useEffect(() => {
    if (!showAdd || restoredDraftKey !== handoffKey) return;
    let draft: RuntimeBindingDraft = {
      addTemplateId, addResourceId, addResourceName, addResourceDesc,
      addPriority, addMatchExpr, addExpiresAt,
    };
    const canConsumeAction = (requestedTemplate || requestCreate) && !catalogState.loading && !!catalogState.data;
    if (canConsumeAction && requestedTemplate) {
      const result = applyRuntimeTemplateChoice(draft, requestedTemplate, catalogState.data!);
      draft = result.draft;
      setAddTemplateId(draft.addTemplateId);
      setAddResourceName(draft.addResourceName);
      if (result.error) {
        toast('warn', result.error === 'disabled'
          ? t('redesign.runtimeTemplateDisabled')
          : t('redesign.runtimeTemplateMissing'));
      }
    }
    persistAddDraft(draft);
    if (canConsumeAction) navigate(consumeRuntimeBindingAction(path, params), { replace: true });
  }, [showAdd, restoredDraftKey, handoffKey, requestedTemplate, requestCreate, catalogState.loading, catalogState.data, addTemplateId, addResourceId, addResourceName, addResourceDesc, addPriority, addMatchExpr, addExpiresAt, persistAddDraft, params, path, navigate, t]);

  function clearHandoffDraft() {
    setRestoredDraftKey(null);
    try { window.sessionStorage.removeItem(handoffKey); } catch { /* Storage may be disabled. */ }
  }

  function closeAdd() {
    clearHandoffDraft();
    setShowAdd(false);
    if (requestCreate || requestedTemplate) navigate(consumeRuntimeBindingAction(path, params), { replace: true });
  }

  function prepareCatalogHandoff() {
    if (!persistAddDraft(addDraft)) return;
    markAddClean(addDraft);
    navigate(runtimeCatalogPath('service-config-templates', params, instanceId));
  }

  useEffect(() => {
    if (editing) {
      const nextMatch = matchExprToEditorString(editing.match_expr);
      const nextTemplateId = editing.ref_template_id || '';
      const nextName = clipField(editing.resource_name ?? '', FIELD_MAX_LENGTH.resource_name);
      const nextDesc = clipField(editing.resource_desc ?? '', FIELD_MAX_LENGTH.resource_desc);
      const nextPriority = editing.priority ?? 0;
      const nextExpires = toDatetimeLocalValue(editing.expires_at);
      setMatchExpr(nextMatch);
      setEditTemplateId(nextTemplateId);
      setEditResourceName(nextName);
      setEditResourceDesc(nextDesc);
      setEditPriority(nextPriority);
      setEditExpiresAt(nextExpires);
      markEditClean({
        editTemplateId: nextTemplateId,
        editResourceName: nextName,
        editResourceDesc: nextDesc,
        editPriority: nextPriority,
        matchExpr: nextMatch,
        editExpiresAt: nextExpires,
      });
    } else {
      setEditTemplateId('');
      setEditResourceName('');
      setEditResourceDesc('');
      setEditPriority(0);
      setEditExpiresAt('');
    }
  }, [editing, instanceId, markEditClean]);

  const canChooseTemplate = !catalogState.loading && !catalogState.error && catalog.some(item => item.enabled !== false);
  const candidates = catalog.map((b) => ({
    id: b.template_id,
    label: b.template_name,
    enabled: b.enabled,
  }));

  function templateLabel(refTemplateId: string): string {
    return templateNameById.get(refTemplateId) || refTemplateId;
  }

  // 当前绑定不在 catalog（已删 / 超 200 / 列表失败）时仍展示，避免空下拉却能保存
  const editCandidates =
    editTemplateId && !candidates.some((c) => c.id === editTemplateId)
      ? [{ id: editTemplateId, label: templateLabel(editTemplateId) }, ...candidates]
      : candidates;

  function toggleCheck(id: string) {
    setChecked((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }

  function toggleAll() {
    setChecked((prev) =>
      prev.size === items.length ? new Set() : new Set(items.map((a) => a.resource_id)),
    );
  }

  async function removeSelected() {
    const selected = items.filter((row) => checked.has(row.resource_id));
    if (!selected.length) return;
    try {
      for (const row of selected) {
        await InstanceServiceResourceApi.remove(instanceId, row.resource_id);
      }
      toast('success', t('success.saved'));
      setChecked(new Set());
      reload();
      bumpGuideRevision();
    } catch (e) {
      toast('danger', e instanceof ApiError ? e.detail : String(e));
    }
  }

  async function saveInstanceServiceResource() {
    if (!editing) return;
    if (!editResourceName.trim()) {
      toast('warn', t('policies.fieldRequired', { field: t('instanceDetail.resourcePanel.serviceResource.resourceName') }));
      return;
    }
    if (!editTemplateId.trim()) {
      toast('warn', t('policies.fieldRequired', { field: t('instanceDetail.resourcePanel.serviceResource.template') }));
      return;
    }
    if (!isInt32(editPriority)) {
      toast('warn', t('instanceDetail.resourcePanel.serviceResource.priorityInvalid'));
      return;
    }
    const err = validateMatchExprModel(parseMatchExpr(matchExpr));
    if (err) {
      toast('danger', t('policies.matchExpr.invalid'));
      return;
    }
    setBusy(true);
    try {
      await InstanceServiceResourceApi.update(instanceId, editing.resource_id, serviceResourceUpdateBody(editing, {
        ref_template_id: editTemplateId.trim(),
        match_exprs: [matchExpr],
        resource_name: editResourceName.trim(),
        resource_desc: editResourceDesc.trim() || null,
        priority: editPriority,
        expires_at: resourceExpiryForUpdate(editing.expires_at, editExpiresAt),
      }));
      toast('success', t('success.saved'));
      setEditing(null);
      reload();
      bumpGuideRevision();
    } catch (e) {
      toast('danger', e instanceof ApiError ? e.detail : String(e));
    } finally {
      setBusy(false);
    }
  }

  const allMatchLabel = t('instanceDetail.resourcePanel.serviceResource.scopeAll');
  const sr = 'instanceDetail.resourcePanel.serviceResource';

  return (
    <div className="cluster-resource-list flex min-w-0 flex-col gap-4">
      <div className="page-header cluster-resource-list__header w-full min-w-0 flex-wrap items-start gap-y-3">
        <ClusterContentHeading section="serviceResources" />
        <div className={`cluster-resource-list__actions${checked.size ? ' cluster-resource-list__actions--selection' : ''}`}>
          {checked.size === 0 ? (
            <>
              <ListSearchInput
                value={searchInput}
                onChange={setSearchInput}
                placeholder={t(`${sr}.searchPlaceholder`)}
                className="cluster-resource-list__search"
              />
              <button className="btn sm" onClick={() => void reload()}>
                {t('common.refresh')}
              </button>
              <button className="btn primary sm" onClick={() => setShowAdd(true)}>
                + {t(`${sr}.add`)}
              </button>
            </>
          ) : (
            <button className="btn danger sm" onClick={() => setConfirmBatchDelete(true)}>
              {t('common.delete')}({checked.size})
            </button>
          )}
        </div>
      </div>

      <div className="card !p-0">
        {loading ? (
          <div className="p-4 text-sm text-muted">{t('common.loading')}</div>
        ) : rosterError ? (
          <div className="p-4 text-sm text-danger" role="alert">{t('errors.loadFailed', { detail: rosterError })}<button type="button" className="btn sm ml-2" onClick={() => void reload()}>{t('common.refresh')}</button></div>
        ) : (
          <div className="overflow-x-auto">
            <table className="table w-max min-w-full">
              <thead>
                <tr>
                  <th style={{ width: 32 }}>
                    <input
                      type="checkbox"
                      checked={items.length > 0 && checked.size === items.length}
                      onChange={toggleAll}
                    />
                  </th>
                  <th>
                    <TableColumnSort
                      label={t(`${sr}.resourceName`)}
                      value={sortBy === 'resource_name' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('resource_name', value)}
                    />
                  </th>
                  <th>{t(`${sr}.resourceDesc`)}</th>
                  <th>
                    <TableColumnSort
                      label={t(`${sr}.template`)}
                      value={sortBy === 'template_name' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('template_name', value)}
                    />
                  </th>
                  <th>{t(`${sr}.scopeLabel`)}</th>
                  <th>
                    <div className="th-filter">
                      <span className="th-filter__label inline-flex items-center gap-1">
                        {t(`${sr}.priority`)}
                        <HintTooltip text={t(`${sr}.priorityHint`)} />
                      </span>
                      <TableColumnSort
                        iconOnly
                        label={t(`${sr}.priority`)}
                        value={sortBy === 'priority' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('priority', value)}
                      />
                    </div>
                  </th>
                  <th>
                    <TableColumnSort
                      label={t(`${sr}.grantedBy`)}
                      value={sortBy === 'granted_by' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('granted_by', value)}
                    />
                  </th>
                  <th>
                    <TableColumnSort
                      label={t(`${sr}.expiresAt`)}
                      value={sortBy === 'expires_at' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('expires_at', value)}
                    />
                  </th>
                  <th>
                    <div className="th-filter">
                      <span className="th-filter__label">{t('common.enabled')}</span>
                      <TableColumnSort
                        iconOnly
                        label={t('common.enabled')}
                        value={sortBy === 'enabled' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('enabled', value)}
                      />
                      <TableColumnFilter
                        iconOnly
                        label={t('common.enabled')}
                        value={enabledFilter}
                        options={[
                          { value: '', label: t('common.all') },
                          { value: 'true', label: t('common.enabled') },
                          { value: 'false', label: t('common.disabled') },
                        ]}
                        onChange={(value) => {
                          setEnabledFilter(value);
                          setPage(1);
                        }}
                      />
                    </div>
                  </th>
                  <th>
                    <TableColumnSort
                      label={t('common.updatedAt')}
                      value={sortBy === 'updated_at' ? sortOrder : ''}
                      options={sortOptions}
                      onChange={(value) => handleSortChange('updated_at', value)}
                    />
                  </th>
                  <th className="whitespace-nowrap min-w-[6rem]">{t('common.actions')}</th>
                </tr>
              </thead>
              <tbody>
                {items.length === 0 ? (
                  <tr>
                    <td colSpan={11}>
                      <Empty text={t('common.empty')} />
                    </td>
                  </tr>
                ) : (
                  items.map((row) => {
                    const tplName = templateLabel(row.ref_template_id);
                    const scopeText = summarizeMatchExpr(row.match_expr, allMatchLabel);
                    return (
                      <tr key={row.resource_id}>
                        <td>
                          <input
                            type="checkbox"
                            checked={checked.has(row.resource_id)}
                            onChange={() => toggleCheck(row.resource_id)}
                          />
                        </td>
                        <td className="align-top">
                          <div className="text-text-strong font-medium break-words">
                            {row.resource_name || row.resource_id}
                          </div>
                          <div className="text-[11px] text-muted mono break-all" title={row.resource_id}>
                            {row.resource_id}
                          </div>
                        </td>
                        <td className="text-sm text-muted max-w-[14rem] break-words">
                          {row.resource_desc || '-'}
                        </td>
                        <td className="align-top">
                          <div className="text-text-strong font-medium break-words">{tplName}</div>
                          <div className="text-[11px] text-muted mono break-all" title={row.ref_template_id}>
                            {row.ref_template_id}
                          </div>
                        </td>
                        <td
                          className="mono text-[11px] text-muted max-w-[14rem]"
                          title={scopeText}
                        >
                          {scopeText}
                        </td>
                        <td className="whitespace-nowrap">
                          <span className="pill accent mono text-[11px] tabular-nums">
                            {row.priority ?? 0}
                          </span>
                        </td>
                        <td className="text-[11px] text-muted whitespace-nowrap">
                          {row.granted_by ?? '-'}
                        </td>
                        <td className="text-[11px] text-muted whitespace-nowrap">
                          {row.expires_at
                            ? formatTime(row.expires_at)
                            : t(`${sr}.neverExpires`)}
                        </td>
                        <td className="whitespace-nowrap">
                          <Switch
                            checked={row.enabled !== false}
                            onChange={(enabled) => {
                              InstanceServiceResourceApi.update(instanceId, row.resource_id, serviceResourceUpdateBody(row, { enabled }))
                                .then(() => {
                                  toast('success', t('success.saved'));
                                  reload();
                                  bumpGuideRevision();
                                })
                                .catch((e) =>
                                  toast('danger', e instanceof ApiError ? e.detail : String(e)),
                                );
                            }}
                            aria-label={
                              row.enabled !== false ? t('common.enabled') : t('common.disabled')
                            }
                          />
                        </td>
                        <td className="mono text-[11px] text-muted whitespace-nowrap">
                          {formatTime(row.updated_at)}
                        </td>
                        <td className="whitespace-nowrap min-w-[9.5rem]">
                          <div className="flex items-center gap-1">
                            <button className="btn sm ghost" onClick={() => setEditing(row)}>
                              {t('common.edit')}
                            </button>
                            <button className="btn sm danger" onClick={() => setDelTarget(row)}>
                              {t('common.delete')}
                            </button>
                          </div>
                        </td>
                      </tr>
                    );
                  })
                )}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {rosterData && (
        <Pagination
          page={page}
          pageSize={pageSize}
          total={rosterData.total ?? items.length}
          onChange={(p, ps) => {
            setPage(p);
            setPageSize(ps);
          }}
        />
      )}

      {showAdd && (
        <Modal
          open
          title={t(`${sr}.add`)}
          onClose={closeAdd}
          dirty={isAddDirty(addDraft)}
          footer={
            <>
              <ModalCancelButton className="btn" />
              <button
                className="btn primary"
                style={{ marginLeft: 8 }}
                disabled={busy || restoredDraftKey !== handoffKey || !!requestedTemplate || catalogState.loading || !!catalogState.error || !catalog.some(item => item.template_id === addTemplateId && item.enabled !== false) || !addResourceName.trim()}
                onClick={async () => {
                  if (!addResourceName.trim()) {
                    toast('warn', t('policies.fieldRequired', { field: t(`${sr}.resourceName`) }));
                    return;
                  }
                  if (!catalog.some(item => item.template_id === addTemplateId && item.enabled !== false)) {
                    toast('warn', t('policies.fieldRequired', { field: t(`${sr}.template`) }));
                    return;
                  }
                  if (!isInt32(addPriority)) {
                    toast('warn', t(`${sr}.priorityInvalid`));
                    return;
                  }
                  if (!isValidOptionalResourceId(addResourceId)) {
                    toast('warn', t(`${sr}.resourceIdHint`));
                    return;
                  }
                  const err = validateMatchExprModel(parseMatchExpr(addMatchExpr));
                  if (err) {
                    toast('danger', t('policies.matchExpr.invalid'));
                    return;
                  }
                  setBusy(true);
                  try {
                    const customId = addResourceId.trim();
                    await InstanceServiceResourceApi.create(instanceId, {
                      ref_template_id: addTemplateId,
                      match_exprs: [addMatchExpr],
                      resource_name: addResourceName.trim(),
                      resource_desc: addResourceDesc.trim() || null,
                      ...(customId ? { resource_id: customId } : {}),
                      priority: addPriority,
                      expires_at: addExpiresAt ? new Date(addExpiresAt).toISOString() : null,
                    });
                    toast('success', t('success.saved'));
                    clearHandoffDraft();
                    setShowAdd(false);
                    setAddTemplateId('');
                    setAddResourceId('');
                    setAddResourceName('');
                    setAddResourceDesc('');
                    setAddPriority(0);
                    setAddMatchExpr('');
                    setAddExpiresAt('');
                    reload();
                    bumpGuideRevision();
                  } catch (e) {
                    toast('danger', e instanceof ApiError ? e.detail : String(e));
                  } finally {
                    setBusy(false);
                  }
                }}
              >
                {t('common.confirm')}
              </button>
            </>
          }
        >
          <ClusterTemplatePicker
            kind="runtime"
            candidates={candidates}
            value={addTemplateId}
            loading={catalogState.loading}
            error={catalogState.error}
            disabled={!!requestedTemplate || restoredDraftKey !== handoffKey}
            onReload={() => void catalogState.reload()}
            onManage={prepareCatalogHandoff}
            onChange={selectedTemplateId => {
              setAddTemplateId(selectedTemplateId);
              const selected = catalog.find(item => item.template_id === selectedTemplateId);
              if (selected && !addResourceName.trim()) {
                setAddResourceName(clipField(selected.template_name || '', FIELD_MAX_LENGTH.resource_name));
              }
            }}
          />
          {canChooseTemplate && <div className="mt-4">
            <label className="block mb-3">
              <FieldLabel>{t(`${sr}.resourceId`)}</FieldLabel>
              <LimitedTextInput
                className="mt-1 mono"
                value={addResourceId}
                maxLength={FIELD_MAX_LENGTH.resource_id}
                onChange={(value) => setAddResourceId(sanitizeResourceIdInput(value))}
                placeholder={t(`${sr}.resourceIdPlaceholder`)}
              />
              <div className="text-[11px] text-muted mt-1">
                {t(`${sr}.resourceIdHint`)}
              </div>
            </label>
            <label className="block mb-3">
              <FieldLabel required>{t(`${sr}.resourceName`)}</FieldLabel>
              <LimitedTextInput
                className="mt-1"
                value={addResourceName}
                maxLength={FIELD_MAX_LENGTH.resource_name}
                onChange={setAddResourceName}
              />
            </label>
            <label className="block mb-3">
              <FieldLabel>{t(`${sr}.resourceDesc`)}</FieldLabel>
              <textarea
                className="textarea mt-1 w-full min-h-[76px]"
                value={addResourceDesc}
                maxLength={FIELD_MAX_LENGTH.resource_desc}
                onChange={(e) => setAddResourceDesc(clipField(e.target.value, FIELD_MAX_LENGTH.resource_desc))}
              />
              <div className="text-[11px] text-muted mt-1 text-right">
                {addResourceDesc.length}/{FIELD_MAX_LENGTH.resource_desc}
              </div>
            </label>
            <label className="block mb-3">
              <div className="flex items-center gap-1">
                <FieldLabel required>{t(`${sr}.priority`)}</FieldLabel>
                <HintTooltip text={t(`${sr}.priorityHint`)} />
              </div>
              <input
                className="input mt-1 w-full"
                type="number"
                step={1}
                min={INT32_MIN}
                max={INT32_MAX}
                value={Number.isInteger(addPriority) ? addPriority : ''}
                onChange={(e) => {
                  const raw = e.target.value;
                  setAddPriority(raw === '' ? NaN : Number(raw));
                }}
              />
              {!Number.isNaN(addPriority) && !isInt32(addPriority) && (
                <div className="text-[11px] text-danger mt-1" role="alert">
                  {t(`${sr}.priorityInvalid`)}
                </div>
              )}
            </label>
            <label className="block mb-3">
              <FieldLabel>{t(`${sr}.scopeLabel`)}</FieldLabel>
              <div className="mt-1">
                <MatchExprEditor agentResourceInstanceId={instanceId} value={addMatchExpr} onChange={setAddMatchExpr} />
              </div>
            </label>
            <label className="block">
              <FieldLabel>{t(`${sr}.expiresAt`)}</FieldLabel>
              <DateTimePicker
                className="mt-1 w-full"
                aria-label={t(`${sr}.expiresAt`)}
                value={addExpiresAt}
                onChange={setAddExpiresAt}
              />
              <div className="text-[11px] text-muted mt-1">{t(`${sr}.expiresHint`)}</div>
            </label>
          </div>}
        </Modal>
      )}

      {editing && (
        <Modal
          open
          size="lg"
          title={t(`${sr}.editGrant`, {
            name: editing.resource_name || templateLabel(editing.ref_template_id),
          })}
          onClose={() => setEditing(null)}
          dirty={isEditDirty(editDraft)}
          footer={
            <>
              <ModalCancelButton className="btn" />
              <button
                className="btn primary"
                style={{ marginLeft: 8 }}
                disabled={busy || catalogState.loading}
                onClick={() => void saveInstanceServiceResource()}
              >
                {t('common.save')}
              </button>
            </>
          }
        >
          <label className="block mb-3">
            <FieldLabel required>{t(`${sr}.resourceName`)}</FieldLabel>
            <LimitedTextInput
              className="mt-1"
              value={editResourceName}
              maxLength={FIELD_MAX_LENGTH.resource_name}
              onChange={setEditResourceName}
            />
          </label>
          <label className="block mb-3">
            <FieldLabel>{t(`${sr}.resourceDesc`)}</FieldLabel>
            <textarea
              className="textarea mt-1 w-full min-h-[76px]"
              value={editResourceDesc}
              maxLength={FIELD_MAX_LENGTH.resource_desc}
              onChange={(e) => setEditResourceDesc(clipField(e.target.value, FIELD_MAX_LENGTH.resource_desc))}
            />
            <div className="text-[11px] text-muted mt-1 text-right">
              {editResourceDesc.length}/{FIELD_MAX_LENGTH.resource_desc}
            </div>
          </label>
          <label className="block mb-3">
            <FieldLabel required>{t(`${sr}.template`)}</FieldLabel>
            <select
              className="select mt-1 w-full"
              value={editTemplateId}
              disabled={catalogState.loading}
              onChange={(e) => setEditTemplateId(e.target.value)}
            >
              <option value="">{t('common.pleaseSelect')}</option>
              {editCandidates.map((c) => (
                <option key={c.id} value={c.id}>
                  {c.label}({c.id})
                </option>
              ))}
            </select>
            <div className="text-[11px] text-muted mt-1">{t(`${sr}.rebindHint`)}</div>
          </label>
          <label className="block mb-3">
            <div className="flex items-center gap-1">
              <FieldLabel required>{t(`${sr}.priority`)}</FieldLabel>
              <HintTooltip text={t(`${sr}.priorityHint`)} />
            </div>
            <input
              className="input mt-1 w-full"
              type="number"
              step={1}
              min={INT32_MIN}
              max={INT32_MAX}
              value={Number.isInteger(editPriority) ? editPriority : ''}
              onChange={(e) => {
                const raw = e.target.value;
                setEditPriority(raw === '' ? NaN : Number(raw));
              }}
            />
            {!Number.isNaN(editPriority) && !isInt32(editPriority) && (
              <div className="text-[11px] text-danger mt-1" role="alert">
                {t(`${sr}.priorityInvalid`)}
              </div>
            )}
          </label>
          <label className="block mb-3">
            <FieldLabel>{t(`${sr}.scopeLabel`)}</FieldLabel>
            <div className="mt-1">
              <MatchExprEditor
                key={editing.resource_id}
                agentResourceInstanceId={instanceId}
                value={matchExpr}
                onChange={setMatchExpr}
              />
            </div>
          </label>
          <label className="block mb-3">
            <FieldLabel>{t(`${sr}.expiresAt`)}</FieldLabel>
            <DateTimePicker
              className="mt-1 w-full"
              aria-label={t(`${sr}.expiresAt`)}
              value={editExpiresAt}
              onChange={setEditExpiresAt}
            />
            <div className="text-[11px] text-muted mt-1">{t(`${sr}.expiresHint`)}</div>
          </label>
        </Modal>
      )}

      <ConfirmDialog
        open={confirmBatchDelete}
        message={t(`${sr}.confirmRemove`, { n: checked.size })}
        danger
        onConfirm={async () => {
          await removeSelected();
          setConfirmBatchDelete(false);
        }}
        onClose={() => setConfirmBatchDelete(false)}
      />

      <ConfirmDialog
        open={!!delTarget}
        message={t(`${sr}.confirmRemove`, { n: 1 })}
        danger
        onConfirm={async () => {
          if (!delTarget) return;
          try {
            await InstanceServiceResourceApi.remove(instanceId, delTarget.resource_id);
            toast('success', t('success.saved'));
            void reload();
            bumpGuideRevision();
          } catch (e) {
            toast('danger', e instanceof ApiError ? e.detail : String(e));
          } finally {
            setDelTarget(null);
          }
        }}
        onClose={() => setDelTarget(null)}
      />
    </div>
  );
}
