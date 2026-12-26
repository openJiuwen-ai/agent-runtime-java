import { useTranslation } from 'react-i18next';
import { useRouter } from '../../router';
import { SkillPrebuiltTemplatesPage } from './SkillPrebuiltTemplatesPage';
import { SourceConfigTemplatesPage } from './SourceConfigTemplatesPage';

/** 技能合页：预置技能 + 技能源（source_config_template kind=skill）。 */
export function SkillsPage() {
  const { t } = useTranslation();
  const { params, navigate } = useRouter();
  const tab = params.get('tab') === 'sources' ? 'sources' : 'presets';
  const setTab = (next: 'presets' | 'sources') =>
    navigate(`/skill-prebuilt-templates${next === 'sources' ? '?tab=sources' : ''}`);

  const header = (
    <div className="min-w-[12rem] max-w-[32rem] shrink-0">
      <div className="page-title truncate" title={t('skillsHub.title')}>
        {t('skillsHub.title')}
      </div>
      <div className="page-subtitle truncate" title={t('skillsHub.subtitle')}>
        {t('skillsHub.subtitle')}
      </div>
    </div>
  );
  const tabs = (
    <div className="tabs-bar max-w-full overflow-x-auto" role="tablist" aria-label={t('skillsHub.title')}>
      <button
        type="button"
        role="tab"
        aria-selected={tab === 'presets'}
        className={`tab ${tab === 'presets' ? 'active' : ''}`}
        onClick={() => setTab('presets')}
      >
        {t('skillsHub.tabPresets')}
      </button>
      <button
        type="button"
        role="tab"
        aria-selected={tab === 'sources'}
        className={`tab ${tab === 'sources' ? 'active' : ''}`}
        onClick={() => setTab('sources')}
      >
        {t('skillsHub.tabSources')}
      </button>
    </div>
  );

  return tab === 'presets' ? (
    <SkillPrebuiltTemplatesPage embedded header={header} tabs={tabs} />
  ) : (
    <SourceConfigTemplatesPage
      embedded
      header={header}
      tabs={tabs}
      fixedKind="skill"
    />
  );
}
