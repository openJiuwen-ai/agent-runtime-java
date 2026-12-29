import { useTranslation } from 'react-i18next';

export function LanguageSwitcher() {
  const { i18n, t } = useTranslation();
  const isZh = i18n.language.startsWith('zh');

  return (
    <div className="lang-switcher" role="group" aria-label={t('auth.language')}>
      <button
        type="button"
        aria-pressed={isZh}
        onClick={() => i18n.changeLanguage('zh')}
        className={`lang-switcher__btn ${isZh ? 'is-active' : ''}`}
      >
        中
      </button>
      <button
        type="button"
        aria-pressed={!isZh}
        onClick={() => i18n.changeLanguage('en')}
        className={`lang-switcher__btn ${!isZh ? 'is-active' : ''}`}
      >
        En
      </button>
    </div>
  );
}
