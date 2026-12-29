import { agentResourceReferencesPath } from '../../utils/agentTemplateNavigation';
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { ConfirmDialog } from '../../components/ConfirmDialog';
import { Empty } from '../../components/Empty';
import { ListSearchInput } from '../../components/ListSearchInput';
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
import { McpTemplateApi } from '../../services/api';
import { toast } from '../../stores/uiStore';
import type { McpTemplate } from '../../types';
import { formatTime, truncate } from '../../utils/format';
import {
  deleteBlockedByReferences,
  disableBlockedByReferences,
  templateInUseMessage,
} from '../../utils/templateInUse';
import { McpTemplateModal } from './McpTemplateModal';
import { ResourceExportButton, ResourceImportButton } from '../../components/ResourceImportExport';
import { WorkspaceNote } from '../../components/WorkspaceNote';

type McpTemplateSortField = 'template_name' | 'description' | 'updated_at';

function entryUrl(row: McpTemplate): string {
  return String(row.mcp_entry?.url ?? '').trim();
}

function entryName(row: McpTemplate): string {
  return String(row.mcp_entry?.name ?? '').trim();
}

function entryTransport(row: McpTemplate): string {
  return String(row.mcp_entry?.transport ?? '').trim();
}

export function McpTemplatesPage({
  embedded = false,
  header,
  tabs,
}: {
  embedded?: boolean;
  header?: ReactNode;
  tabs?: ReactNode;
} = {}) {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  const { navigate } = useRouter();
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [enabledFilter, setEnabledFilter] = useState('');
  const [sortBy, setSortBy] = useState<McpTemplateSortField | ''>('');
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

  const handleSortChange = (field: McpTemplateSortField, value: ColumnSortValue) => {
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
      McpTemplateApi.list({
        page,
        page_size: pageSize,
        search: searchQuery,
        enabled: enabledFilter === '' ? undefined : enabledFilter === 'true',
        sort_by: sortBy || undefined,
        sort_order: sortBy ? sortOrder : undefined,
      }),
    [page, pageSize, searchQuery, enabledFilter, sortBy, sortOrder],
  );
  const [items, setItems] = useState<McpTemplate[]>([]);
  const [editing, setEditing] = useState<McpTemplate | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<McpTemplate | null>(null);
  const [togglingId, setTogglingId] = useState<string | null>(null);

  useEffect(() => setPage(1), [searchQuery]);
  useEffect(() => {
    if (data?.items) setItems(data.items);
  }, [data]);

  const toggleEnabled = async (row: McpTemplate, enabled: boolean) => {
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
      await McpTemplateApi.update(row.template_id, { enabled });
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
      toast('danger', localized ?? t('errors.saveFailedGeneric'));
    } finally {
      setTogglingId(null);
    }
  };

  const requestDelete = (row: McpTemplate) => {
    const blocked = deleteBlockedByReferences(row.reference_count, t);
    if (blocked) {
      toast('warn', blocked);
      return;
    }
    setDeleteTarget(row);
  };

  return (
    <>
      <div className="flex min-w-0 flex-col gap-4">
        <div className="page-header page-hero w-full min-w-0 flex-wrap items-start gap-y-3">
          {header ?? (!embedded && (
            <div className="min-w-[7.5rem] max-w-[20rem] shrink-0 sm:max-w-[32rem]">
              <div className="page-title truncate">{t('mcpTemplate.title')}</div>
              <div className="page-subtitle truncate">{t('mcpTemplate.subtitle')}</div>
            </div>
          ))}
          <div className="flex min-w-0 flex-1 flex-wrap items-center justify-end gap-2">
            <ListSearchInput
              value={searchInput}
              onChange={setSearchInput}
              placeholder={t('mcpTemplate.searchPlaceholder')}
              className="basis-full sm:basis-auto"
            />
            <button className="btn sm" onClick={() => void reload()}>{t('common.refresh')}</button>
            <ResourceImportButton resourceType="mcp" onImported={() => void reload()} />
            <button
              className="btn primary sm"
              onClick={() => {
                setEditing(null);
                setModalOpen(true);
              }}
            >
              + {t('mcpTemplate.new')}
            </button>
          </div>
        </div>
        {tabs}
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
                        label={t('mcpTemplate.templateName')}
                        value={sortBy === 'template_name' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('template_name', value)}
                      />
                    </th>
                    <th>
                      <TableColumnSort
                        label={t('mcpTemplate.templateDescription')}
                        value={sortBy === 'description' ? sortOrder : ''}
                        options={sortOptions}
                        onChange={(value) => handleSortChange('description', value)}
                      />
                    </th>
                    <th>{t('mcpTemplate.mcpName')}</th>
                    <th>{t('mcpTemplate.transport')}</th>
                    <th>{t('mcpTemplate.url')}</th>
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
                    <th>{t('mcpTemplate.referenceCount')}</th>
                    <th>
                      <TableColumnSort
                        label={t('mcpTemplate.updatedAt')}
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
                    <tr><td colSpan={9}><Empty text={t('common.empty')} /></td></tr>
                  ) : items.map((row) => (
                    <tr key={row.template_id}>
                      <td className="align-top">
                        <div className="font-medium text-text-strong">{row.template_name}</div>
                        <div className="mono text-[11px] text-muted">{row.template_id}</div>
                      </td>
                      <td className="max-w-[14rem] text-[11px] text-muted" title={row.description ?? undefined}>
                        {row.description ? truncate(row.description, 48) : '—'}
                      </td>
                      <td className="mono max-w-[12rem] break-all text-xs">{entryName(row) || '—'}</td>
                      <td className="whitespace-nowrap">
                        {entryTransport(row) ? <span className="tag">{entryTransport(row)}</span> : '—'}
                      </td>
                      <td className="mono max-w-[16rem] text-[11px] text-muted" title={entryUrl(row)}>
                        {entryUrl(row) ? truncate(entryUrl(row), 40) : '—'}
                      </td>
                      <td>
                        <Switch
                          checked={row.enabled}
                          disabled={togglingId === row.template_id}
                          aria-label={`${row.template_name} ${row.enabled ? t('common.enabled') : t('common.disabled')}`}
                          onChange={(enabled) => void toggleEnabled(row, enabled)}
                        />
                      </td>
                      <td className="whitespace-nowrap">
                        {row.reference_count > 0 ? (
                          <button type="button"
                            className="tag cursor-pointer"
                            title={t('mcpTemplate.referenceHint')}
                            onClick={() => navigate(agentResourceReferencesPath('mcp', row.template_id, row.template_name))}
                          >
                            {row.reference_count}
                          </button>
                        ) : (
                          <span className="text-[11px] text-muted">0</span>
                        )}
                      </td>
                      <td className="mono whitespace-nowrap text-[11px] text-muted">
                        {formatTime(row.updated_at)}
                      </td>
                      <td className="whitespace-nowrap">
                        <div className="flex gap-1">
                          <button
                            className="btn sm ghost"
                            onClick={() => {
                              setEditing(row);
                              setModalOpen(true);
                            }}
                          >
                            {t('common.edit')}
                          </button>
                          <ResourceExportButton resourceType="mcp" resourceIds={[row.template_id]} />
                          <button className="btn sm danger" onClick={() => requestDelete(row)}>
                            {t('common.delete')}
                          </button>
                        </div>
                      </td>
                    </tr>
                  ))}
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

        {!embedded && (
          <WorkspaceNote title={t('mcpTemplate.title')}>
            {t('mcpTemplate.subtitle')}
            {zh ? '。' : '. '}
            {zh
              ? '保存后，在 Agent 或集群配置中引用；修改已被引用的资源前，请先查看关联模板和集群。'
              : 'Reference saved resources from an Agent or cluster configuration. Review linked templates and clusters before changing a referenced resource.'}
          </WorkspaceNote>
        )}
      </div>
      <McpTemplateModal
        open={modalOpen}
        template={editing}
        onClose={() => setModalOpen(false)}
        onSaved={() => {
          setModalOpen(false);
          void reload();
        }}
      />
      <ConfirmDialog
        open={!!deleteTarget}
        message={t('mcpTemplate.deleteConfirm')}
        danger
        onConfirm={async () => {
          if (!deleteTarget) return;
          try {
            await McpTemplateApi.remove(deleteTarget.template_id);
            toast('success', t('success.deleted'));
            void reload();
          } catch (deleteError) {
            const localized = templateInUseMessage(deleteError, t, 'delete');
            toast('danger', localized ?? t('errors.deleteFailedGeneric'));
          }
        }}
        onClose={() => setDeleteTarget(null)}
      />
    </>
  );
}
