import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../../auth/AuthContext';
import { useRouter } from '../../router';
import { hasPermission, isPlatformAdmin, isWorkspaceQuotaEnabled } from '../../services/api';
import { clusterSettingSections, type ClusterSettingSection } from '../../utils/clusterNavigation';
import { LogMaskingTab } from './instanceConfigPanel/LogMaskingTab';
import { ContentMaskingTab } from './instanceConfigPanel/ContentMaskingTab';
import { LoggingTab } from './instanceConfigPanel/LoggingTab';
import { AuditLogTab } from './instanceConfigPanel/AuditLogTab';
import { CronPolicyTab } from './instanceConfigPanel/CronPolicyTab';
import { OtherConfigTab } from './instanceConfigPanel/OtherConfigTab';
import { WorkspaceQuotaPanel } from './instanceQuotaPanel/WorkspaceQuotaPanel';
import { TeamQuotaPanel } from './instanceQuotaPanel/TeamQuotaPanel';
import { SwarmflowPanel } from './instanceQuotaPanel/SwarmflowPanel';
import './ClusterOtherSettingsPanel.css';

type Setting = { id: ClusterSettingSection; title: string; description: string; unavailable?: string; content?: ReactNode };
type SettingGroup = { id: string; title: string; description: string; items: Setting[] };

/** One mounted editor per section: navigating the directory never discards edits. */
export function ClusterOtherSettingsPanel({ instanceId }: { instanceId: string }) {
  const { t } = useTranslation();
  const { user } = useAuth();
  const { path, params, navigate } = useRouter();
  const admin = isPlatformAdmin(user);
  const quotaRead = hasPermission(user, 'quota:read');
  const workspaceEnabled = isWorkspaceQuotaEnabled(user);
  const requestedRaw = params.get('setting');
  // 旧书签 setting=advanced → 默认语言区段 other
  const requested = requestedRaw === 'advanced' ? 'other' : requestedRaw;
  const initial = clusterSettingSections.includes(requested as ClusterSettingSection) ? requested as ClusterSettingSection : 'log-masking';
  const [active, setActive] = useState<ClusterSettingSection>(initial);
  const compactDirectory = useRef<HTMLLabelElement>(null);
  const content = useRef<HTMLDivElement>(null);
  const sections = useRef<Partial<Record<ClusterSettingSection, HTMLElement>>>({});
  const pendingAnchor = useRef<ClusterSettingSection | null>(requested ? initial : null);
  const emittedQuery = useRef<string | null | undefined>(undefined);
  const route = useRef({ path, params, navigate });
  route.current = { path, params, navigate };

  const directoryOffset = useCallback((container: HTMLElement) => {
    const height = compactDirectory.current?.getBoundingClientRect().height || 0;
    // Sticky positioning starts at the scroll container's padded content edge.
    return height ? height + (parseFloat(getComputedStyle(container).paddingTop) || 0) : 0;
  }, []);

  const writeAnchor = useCallback((id: ClusterSettingSection, replace: boolean) => {
    const current = route.current;
    // A queued scroll callback must not undo navigation to another cluster tab.
    if (!window.location.pathname.endsWith(current.path)) return;
    if (current.params.get('setting') === id) return;
    const query = new URLSearchParams(current.params);
    query.set('setting', id);
    emittedQuery.current = id;
    current.navigate(`${current.path}?${query}`, { replace });
  }, []);

  const alignAnchor = useCallback((id: ClusterSettingSection) => {
    const container = content.current?.closest<HTMLElement>('main.content');
    const section = sections.current[id];
    if (!container || !section) return;
    const top = section.getBoundingClientRect().top - container.getBoundingClientRect().top + container.scrollTop;
    const offset = directoryOffset(container) + 16;
    container.scrollTo({ top: Math.max(0, top - offset), behavior: 'auto' });
  }, [directoryOffset]);

  const locate = (id: ClusterSettingSection) => {
    pendingAnchor.current = id;
    setActive(id);
    alignAnchor(id);
    writeAnchor(id, false);
  };

  useEffect(() => {
    if (requested === emittedQuery.current) { emittedQuery.current = undefined; return; }
    if (!requested) {
      pendingAnchor.current = null;
      setActive('log-masking');
      content.current?.closest('main.content')?.scrollTo({ top: 0, behavior: 'auto' });
      return;
    }
    const id = clusterSettingSections.includes(requested as ClusterSettingSection) ? requested as ClusterSettingSection : 'log-masking';
    pendingAnchor.current = id;
    setActive(id);
    alignAnchor(id);
  }, [requested, alignAnchor]);

  useEffect(() => {
    const container = content.current?.closest<HTMLElement>('main.content');
    const body = content.current;
    if (!container || !body) return;
    let frame = 0;
    const manualScroll = () => { pendingAnchor.current = null; };
    const onKey = (event: KeyboardEvent) => {
      const target = event.target;
      if (target instanceof HTMLElement && !target.closest('input, textarea, select, [contenteditable="true"]') && ['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '].includes(event.key)) manualScroll();
    };
    const onScroll = () => {
      if (pendingAnchor.current) return;
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => {
        const top = container.getBoundingClientRect().top + directoryOffset(container) + 40;
        let current: ClusterSettingSection = 'log-masking';
        for (const id of clusterSettingSections) {
          if (sections.current[id] && sections.current[id]!.getBoundingClientRect().top <= top) current = id;
        }
        if (container.scrollTop + container.clientHeight >= container.scrollHeight - 4) current = clusterSettingSections[clusterSettingSections.length - 1];
        setActive(current);
        writeAnchor(current, true);
      });
    };
    const resize = new ResizeObserver(() => { if (pendingAnchor.current) alignAnchor(pendingAnchor.current); });
    resize.observe(body);
    if (compactDirectory.current) resize.observe(compactDirectory.current);
    container.addEventListener('wheel', manualScroll, { passive: true });
    container.addEventListener('touchstart', manualScroll, { passive: true });
    container.addEventListener('pointerdown', manualScroll);
    window.addEventListener('keydown', onKey);
    container.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      resize.disconnect(); cancelAnimationFrame(frame);
      container.removeEventListener('wheel', manualScroll);
      container.removeEventListener('touchstart', manualScroll);
      container.removeEventListener('pointerdown', manualScroll);
      window.removeEventListener('keydown', onKey);
      container.removeEventListener('scroll', onScroll);
    };
  }, [alignAnchor, writeAnchor, directoryOffset]);

  const adminOnly = !admin ? t('redesign.otherSettings.adminRequired') : undefined;
  const quotaOnly = !quotaRead ? t('redesign.otherSettings.quotaReadRequired') : undefined;
  const groups: SettingGroup[] = [
    { id: 'logs', title: t('redesign.otherSettings.logsGroupTitle'), description: t('redesign.otherSettings.logsGroupDesc'), items: [
      { id: 'log-masking', title: t('redesign.otherSettings.logMaskingTitle'), description: t('redesign.otherSettings.logMaskingDesc'), unavailable: adminOnly, content: admin && <LogMaskingTab instanceId={instanceId} /> },
      { id: 'content-masking', title: t('redesign.otherSettings.contentMaskingTitle'), description: t('redesign.otherSettings.contentMaskingDesc'), unavailable: adminOnly, content: admin && <ContentMaskingTab instanceId={instanceId} /> },
      { id: 'logging', title: t('redesign.otherSettings.loggingTitle'), description: t('redesign.otherSettings.loggingDesc'), unavailable: adminOnly, content: admin && <LoggingTab instanceId={instanceId} /> },
      { id: 'audit-log', title: t('redesign.otherSettings.auditLogTitle'), description: t('redesign.otherSettings.auditLogDesc'), unavailable: adminOnly, content: admin && <AuditLogTab instanceId={instanceId} /> },
    ] },
    { id: 'quotas', title: t('redesign.otherSettings.quotasGroupTitle'), description: t('redesign.otherSettings.quotasGroupDesc'), items: [
      // cron-policy API 挂在 require_admin 下，入口与日志类一致用 adminOnly（不是 quota:read）
      { id: 'cron-quota', title: t('redesign.otherSettings.cronQuotaTitle'), description: t('redesign.otherSettings.cronQuotaDesc'), unavailable: adminOnly, content: admin && <CronPolicyTab instanceId={instanceId} /> },
      { id: 'workspace-quota', title: t('redesign.otherSettings.workspaceQuotaTitle'), description: t('redesign.otherSettings.workspaceQuotaDesc'), unavailable: quotaOnly || (!workspaceEnabled ? t('redesign.otherSettings.workspaceQuotaDisabled') : undefined), content: quotaRead && workspaceEnabled && <WorkspaceQuotaPanel instanceId={instanceId} /> },
      { id: 'team-quota', title: t('redesign.otherSettings.teamQuotaTitle'), description: t('redesign.otherSettings.teamQuotaDesc'), unavailable: quotaOnly, content: quotaRead && <TeamQuotaPanel instanceId={instanceId} /> },
      { id: 'team-swarmflow', title: t('redesign.otherSettings.swarmflowTitle'), description: t('redesign.otherSettings.swarmflowDesc'), unavailable: quotaOnly, content: quotaRead && <SwarmflowPanel instanceId={instanceId} /> },
    ] },
    { id: 'other-config', title: t('redesign.otherSettings.miscGroupTitle'), description: t('redesign.otherSettings.miscGroupDesc'), items: [
      { id: 'other', title: t('redesign.otherSettings.defaultLanguageTitle'), description: t('redesign.otherSettings.defaultLanguageDesc'), unavailable: adminOnly, content: admin && <OtherConfigTab instanceId={instanceId} /> },
    ] },
  ];

  return <section className="cluster-settings" aria-label={t('redesign.otherSettings.title')}>
    <div className="cluster-settings-layout">
      <label className="cluster-settings-compact-directory" ref={compactDirectory}><span>{t('redesign.otherSettings.jumpToSetting')}</span><select className="select" value={active} onChange={event => locate(event.target.value as ClusterSettingSection)}>{groups.map(group => <optgroup key={group.id} label={group.title}>{group.items.map(item => <option key={item.id} value={item.id}>{item.title}{item.unavailable ? ` · ${item.unavailable}` : ''}</option>)}</optgroup>)}</select></label>
      <nav className="cluster-settings-directory" aria-label={t('redesign.otherSettings.directory')}>{groups.map(group => <div className="cluster-settings-directory__group" key={group.id}><h3>{group.title}</h3>{group.items.map(item => <button key={item.id} className={`cluster-settings-directory__item ${active === item.id ? 'active' : ''}`} aria-current={active === item.id ? 'location' : undefined} aria-controls={`cluster-setting-${item.id}`} onClick={() => locate(item.id)}><span>{item.title}</span>{item.unavailable && <span className="cluster-settings-directory__status">{t('redesign.otherSettings.restricted')}</span>}</button>)}</div>)}</nav>
      <div className="cluster-settings-scroll" role="region" aria-label={t('redesign.otherSettings.content')}>
        <div className="cluster-settings-content" ref={content}>{groups.map(group => <div className="cluster-settings-group" key={group.id}>
          <header className="cluster-settings-group__header"><h3>{group.title}</h3><p>{group.description}</p></header>
          {group.items.map(item => <section id={`cluster-setting-${item.id}`} key={item.id} ref={node => { if (node) sections.current[item.id] = node; }} className="cluster-setting-card" aria-labelledby={`cluster-setting-title-${item.id}`}>
            <header className="cluster-setting-card__header"><div><h4 id={`cluster-setting-title-${item.id}`}>{item.title}</h4><p>{item.description}</p></div><span className={`tag ${item.unavailable ? '' : 'cluster-setting-card__badge'}`}>{item.unavailable || t('redesign.otherSettings.saveIndependently')}</span></header>
            <div className="cluster-setting-card__body">{item.unavailable ? <div className="cluster-settings-unavailable"><span aria-hidden="true">⊘</span><div><strong>{item.unavailable}</strong><p>{item.id === 'workspace-quota' && !workspaceEnabled ? t('redesign.otherSettings.workspaceQuotaDisabledHint') : t('redesign.otherSettings.contactAdmin')}</p></div></div> : item.content}</div>
          </section>)}
        </div>)}</div>
      </div>
    </div>
  </section>;
}
