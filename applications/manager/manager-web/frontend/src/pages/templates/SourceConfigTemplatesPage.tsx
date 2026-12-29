import { agentResourceReferencesPath } from '../../utils/agentTemplateNavigation';
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfirmDialog } from '../../components/ConfirmDialog';
import { Empty } from '../../components/Empty';
import { ListSearchInput } from '../../components/ListSearchInput';
import { ResourceExportButton, ResourceImportButton } from '../../components/ResourceImportExport';
import { Pagination } from '../../components/Pagination';
import { Switch } from '../../components/Switch';
import { TableColumnFilter } from '../../components/TableColumnFilter';
import {
  TableColumnSort,
  type ColumnSortValue,
} from '../../components/TableColumnSort';
import { useAsync } from '../../hooks/useAsync';
import { useListSearch } from '../../hooks/useListSearch';
import { useRouter } from '../../router';
import { ApiError, SourceConfigTemplateApi } from '../../services/api';
import { toast } from '../../stores/uiStore';
import type { SourceConfigKind, SourceConfigTemplate } from '../../types';
import { formatTime, truncate } from '../../utils/format';
import {
  deleteBlockedByReferences,
  disableBlockedByReferences,
  templateInUseMessage,
} from '../../utils/templateInUse';
import { SourceConfigTemplateModal } from './SourceConfigTemplateModal';

type SortField = 'template_name' | 'description' | 'kind' | 'updated_at';

export function SourceConfigTemplatesPage({
  embedded = false,
  header,
  tabs,
  fixedKind,
}: {
  embedded?: boolean;
  header?: ReactNode;
  tabs?: ReactNode;
  /** When set, hide kind filter/tabs and lock create/edit to this kind. */
  fixedKind?: SourceConfigKind;
} = {}) {
  const { t } = useTranslation();
  const { navigate, params } = useRouter();
  const kindFromQuery = (params.get('kind') || '').trim().toLowerCase();
  const activeKind: SourceConfigKind | '' = fixedKind
    || (kindFromQuery === 'skill' || kindFromQuery === 'connector' || kindFromQuery === 'plugin'
      ? kindFromQuery
      : '');
  const workbookType = activeKind ? `${activeKind}-source` : 'source-config';

  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [enabledFilter, setEnabledFilter] = useState('');
  const [sortBy, setSortBy] = useState<SortField | ''>('');
  const [sortOrder, setSortOrder] = useState<'asc' | 'desc'>('asc');
  const { searchInput, setSearchInput, searchQuery } = useListSearch();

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
      setSortBy('');
      setSortOrder('asc');
    } else {
      setSortBy(field);
      setSortOrder(value);
    }
    setPage(1);
  };

  const { data, loading, error, reload } = useAsync(
    () =>
      SourceConfigTemplateApi.list({
        page,
        page_size: pageSize,
        search: searchQuery,
        kind: activeKind || undefined,
        enabled: enabledFilter === '' ? undefined : enabledFilter === 'true',
        sort_by: sortBy || undefined,
        sort_order: sortBy ? sortOrder : undefined,
      }),
    [page, pageSize, searchQuery, activeKind, enabledFilter, sortBy, sortOrder],
  );

  const [items, setItems] = useState<SourceConfigTemplate[]>([]);
  const [editing, setEditing] = useState<SourceConfigTemplate | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<SourceConfigTemplate | null>(null);
  const [togglingId, setTogglingId] = useState<string | null>(null);

  useEffect(() => setPage(1), [searchQuery, activeKind]);
  useEffect(() => {
    if (data?.items) setItems(data.items);
  }, [data]);

  const setKindTab = (kind: SourceConfigKind | '') => {
    if (fixedKind) return;
    const next = kind ? `?kind=${kind}` : '';
    navigate(`/source-config-templates${next}`);
  };

  const toggleEnabled = async (row: SourceConfigTemplate, enabled: boolean) => {
    if (togglingId) return;
    const blocked = disableBlockedByReferences(enabled, row.reference_count, t);
    if (blocked) {
      toast('warn', blocked);
      return;
    }
    const previous = row.enabled;
    setItems((current) =>
      current.map((item) => (item.template_id === row.template_id ? { ...item, enabled } : item)),
    );
    setTogglingId(row.template_id);
    try {
      await SourceConfigTemplateApi.update(row.template_id, { enabled });
      if (enabledFilter !== '' && enabled !== (enabledFilter === 'true')) {
        setItems((list) => list.filter((item) => item.template_id !== row.template_id));
      }
      toast('success', t('success.saved'));
    } catch (toggleError) {
      setItems((current) =>
        current.map((item) =>
          item.template_id === row.template_id ? { ...item, enabled: previous } : item,
        ),
      );
      const localized = templateInUseMessage(toggleError, t, 'disable');
      toast('danger', localized ?? t('errors.saveFailed', {
        detail: toggleError instanceof ApiError ? toggleError.detail : (toggleError as Error).message,
      }));
    } finally {
      setTogglingId(null);
    }
  };

  const requestDelete = (row: SourceConfigTemplate) => {
    const blocked = deleteBlockedByReferences(row.reference_count, t);
    if (blocked) {
      toast('warn', blocked);
      return;
    }
    setDeleteTarget(row);
  };

  const kindTabs = !fixedKind && !embedded ? (
    <div className="tabs-bar max-w-full overflow-x-auto" role="tablist" aria-label={t('sourceConfigTemplate.title')}>
      {(['', 'skill', 'connector', 'plugin'] as const).map((kind) => (
        <button
          key={kind || 'all'}
          type="button"
          role="tab"
          aria-selected={activeKind === kind}
          className={`tab ${activeKind === kind ? 'active' : ''}`}
          onClick={() => setKindTab(kind)}
        >
          {kind
            ? t(`sourceConfigTemplate.kind_${kind}`)
            : t('sourceConfigTemplate.kindAll')}
        </button>
      ))}
    </div>
  ) : null;

  return (
    <>
      <div className="flex min-w-0 flex-col gap-4">
        <div className="page-header page-hero w-full min-w-0 flex-wrap items-start gap-y-3">
          {header ?? (!embedded && (
            <div className="min-w-[7.5rem] max-w-[20rem] shrink-0 sm:max-w-[32rem]">
              <div className="page-title truncate">{t('sourceConfigTemplate.title')}</div>
              <div className="page-subtitle truncate">{t('sourceConfigTemplate.subtitle')}</div>
            </div>
          ))}
          <div className="flex min-w-0 flex-1 flex-wrap items-center justify-end gap-2">
            <ListSearchInput
              value={searchInput}
              onChange={setSearchInput}
              placeholder={t('sourceConfigTemplate.searchPlaceholder')}
              className="basis-full sm:basis-auto"
            />
            <button className="btn sm" onClick={() => void reload()}>{t('common.refresh')}</button>
            <ResourceImportButton key={workbookType} resourceType={workbookType} onImported={() => void reload()} />
            <button
              className="btn primary sm"
              onClick={() => {
                setEditing(null);
                setModalOpen(true);
              }}
            >
              + {fixedKind
                ? t(`sourceConfigTemplate.new_${fixedKind}`, { defaultValue: t('sourceConfigTemplate.new') })
                : t('sourceConfigTemplate.new')}
            </button>
          </div>
        </div>
        {tabs}
        {kindTabs}
        <div className="card manager-page-table manager-page-table--hug !p-0">
          {loading ? (
            <div className="p-4 text-sm text-muted">{t('common.loading')}</div>
          ) : error ? (
            <div className="p-4 text-sm text-danger">{t('errors.loadFailed', { detail: error })}</div>
          ) : (
            <div className="overflow-x-auto">
              <table className="table w-max min-w-full">
                <thead>
                  <tr>
                    <th>
                      <TableColumnSort
                        label={t('sourceConfigTemplate.templateName')}
                        value={sortBy === 'template_name' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('template_name', value)}
                      />
                    </th>
                    {!fixedKind ? <th>{t('sourceConfigTemplate.kind')}</th> : null}
                    <th>{t('sourceConfigTemplate.sourceId')}</th>
                    <th>{t('sourceConfigTemplate.providerType')}</th>
                    <th>
                      <TableColumnFilter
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
                    </th>
                    <th>{t('sourceConfigTemplate.referenceCount')}</th>
                    <th>
                      <TableColumnSort
                        label={t('sourceConfigTemplate.updatedAt')}
                        value={sortBy === 'updated_at' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('updated_at', value)}
                      />
                    </th>
                    <th>{t('common.actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {items.length === 0 ? (
                    <tr><td colSpan={fixedKind ? 7 : 8}><Empty text={t('common.empty')} /></td></tr>
                  ) : items.map((row) => {
                    const entry = row.source_entry || {};
                    const options = entry.options && typeof entry.options === 'object' && !Array.isArray(entry.options)
                      ? (entry.options as Record<string, unknown>)
                      : {};
                    const plazaDisplayName = String(options.display_name || '').trim();
                    return (
                      <tr key={row.template_id}>
                        <td className="align-top">
                          <div className="font-medium text-text-strong">{row.template_name}</div>
                          <div className="mono text-[11px] text-muted">{row.template_id}</div>
                          {row.description ? (
                            <div className="mt-1 max-w-[14rem] text-[11px] text-muted" title={row.description}>
                              {truncate(row.description, 48)}
                            </div>
                          ) : null}
                          {plazaDisplayName ? (
                            <div className="mt-1 text-[11px] text-muted" title={plazaDisplayName}>
                              {t('sourceConfigTemplate.displayName')}: {truncate(plazaDisplayName, 32)}
                            </div>
                          ) : null}
                        </td>
                        {!fixedKind ? (
                          <td><span className="tag">{t(`sourceConfigTemplate.kind_${row.kind}`, { defaultValue: row.kind })}</span></td>
                        ) : null}
                        <td className="mono text-xs">{String(entry.source_id || '—')}</td>
                        <td className="mono text-xs">{String(entry.provider_type || '—')}</td>
                        <td>
                          <Switch
                            checked={row.enabled}
                            disabled={togglingId === row.template_id}
                            aria-label={row.enabled ? t('common.enabled') : t('common.disabled')}
                            onChange={(enabled) => void toggleEnabled(row, enabled)}
                          />

                        </td>
                        <td>
                          {row.reference_count > 0 ? (
                            <button
                              type="button"
                              className="tag cursor-pointer"
                              title={t('sourceConfigTemplate.referenceHint')}
                              onClick={() => navigate(agentResourceReferencesPath('source-config', row.template_id, row.template_name))}
                            >
                              {row.reference_count}
                            </button>
                          ) : (
                            <span className="text-[11px] text-muted">0</span>
                          )}
                        </td>
                        <td className="whitespace-nowrap text-xs text-muted">{formatTime(row.updated_at)}</td>
                        <td className="whitespace-nowrap">
                          <div className="flex gap-1">
                            <ResourceExportButton resourceType={workbookType} resourceIds={[row.template_id]} />
                            <button
                              className="btn sm ghost"
                              onClick={() => {
                                setEditing(row);
                                setModalOpen(true);
                              }}
                            >
                              {t('common.edit')}
                            </button>
                            <button className="btn sm danger" onClick={() => requestDelete(row)}>
                              {t('common.delete')}
                            </button>
                          </div>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </div>
        {data ? (
          <Pagination
            page={page}
            pageSize={pageSize}
            total={data.total ?? data.items.length}
            onChange={(nextPage, nextSize) => {
              setPage(nextPage);
              setPageSize(nextSize);
            }}
          />
        ) : null}
      </div>
      <SourceConfigTemplateModal
        open={modalOpen}
        template={editing}
        defaultKind={(fixedKind || activeKind || 'connector') as SourceConfigKind}
        lockKind={Boolean(fixedKind)}
        onClose={() => setModalOpen(false)}
        onSaved={() => {
          setModalOpen(false);
          void reload();
        }}
      />
      <ConfirmDialog
        open={!!deleteTarget}
        message={t('sourceConfigTemplate.deleteConfirm')}
        danger
        onConfirm={async () => {
          if (!deleteTarget) return;
          try {
            await SourceConfigTemplateApi.remove(deleteTarget.template_id);
            toast('success', t('success.deleted'));
            void reload();
          } catch (deleteError) {
            const localized = templateInUseMessage(deleteError, t, 'delete');
            toast('danger', localized ?? t('errors.deleteFailed', {
              detail: deleteError instanceof ApiError ? deleteError.detail : (deleteError as Error).message,
            }));
          }
        }}
        onClose={() => setDeleteTarget(null)}
      />
    </>
  );
}
