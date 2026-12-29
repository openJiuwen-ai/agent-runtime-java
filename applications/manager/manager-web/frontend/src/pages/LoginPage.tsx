import { FormEvent, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import { LanguageSwitcher } from '../components/LanguageSwitcher';
import { ApiError, AuthApi, FederationConnection } from '../services/api';
import { getDocsEntryPath } from '../docs/eeSources';
import { getProductName } from '../utils/env';
import { beginBrowserLogin } from '../auth/federation/client';
import './LoginPage.css';

export function LoginPage({ denied = false }: { denied?: boolean }) {
  const { t, i18n } = useTranslation();
  const { completeFederatedLogin, login } = useAuth();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [connections, setConnections] = useState<FederationConnection[]>([]);
  const exchangeStarted = useRef(false);

  useEffect(() => {
    let cancelled = false;
    void AuthApi.federationConnections()
      .then((result) => {
        if (!cancelled) setConnections(result.connections);
      })
      .catch(() => {
        if (!cancelled) setConnections([]);
      });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    if (params.has('federation_error')) {
      window.history.replaceState({}, '', '/auth');
      setError('auth.federationFailed');
      return;
    }
    const code = params.get('federation_code');
    if (!code || exchangeStarted.current) return;
    exchangeStarted.current = true;
    setSubmitting(true);
    window.history.replaceState({}, '', '/auth');
    void completeFederatedLogin(code)
      .catch(() => setError('auth.federationFailed'))
      .finally(() => setSubmitting(false));
  }, [completeFederatedLogin]);

  async function onSubmit(e: FormEvent) {
    e.preventDefault();
    setError('');
    setSubmitting(true);
    try {
      await login(username.trim(), password);
    } catch (err) {
      // 后端用稳定 code(auth_bad_credentials / auth_disabled)→ 映射到双语文案;
      // 未知错误回退到通用句子,保证始终是规整句子。
      const codeMsg: Record<string, string> = {
        auth_bad_credentials: 'auth.errBadCredentials',
        auth_disabled: 'auth.errDisabled',
      };
      const detail = err instanceof ApiError ? err.detail : '';
      setError(codeMsg[detail] ?? 'auth.loginFailed');
    } finally {
      setSubmitting(false);
    }
  }

  async function onEnterpriseLogin(connection: FederationConnection) {
    setError('');
    setSubmitting(true);
    try {
      if (connection.flow === 'browser_pkce') await beginBrowserLogin(connection.connection_id);
      else AuthApi.beginFederatedLogin(connection.connection_id);
    } catch {
      setError('auth.federationFailed');
      setSubmitting(false);
    }
  }

  return (
    <div className="login-page relative flex items-center justify-center h-screen p-8">
      <div className="absolute right-6 top-6 z-10" data-testid="login-language-switcher">
        <LanguageSwitcher />
      </div>
      <form className="card login-page__card" style={{ width: 360 }} onSubmit={onSubmit}>
        <div className="flex items-center gap-2 mb-4">
          <img src="/logo.svg" alt={getProductName()} style={{ height: 28 }} />
          <div className="card-title">{t('auth.loginTitle')}</div>
        </div>

        <label className="label" htmlFor="login-username">{t('auth.username')}</label>
        <input
          id="login-username"
          className="input"
          autoFocus
          autoComplete="username"
          value={username}
          onChange={(e) => setUsername(e.target.value)}
        />

        <label className="label mt-3" htmlFor="login-password">{t('auth.password')}</label>
        <input
          id="login-password"
          className="input"
          type="password"
          autoComplete="current-password"
          value={password}
          onChange={(e) => setPassword(e.target.value)}
        />

        {denied && !error && <div className="text-danger text-sm mt-3">{t('auth.managerAccessRequired')}</div>}
        {error && <div className="text-danger text-sm mt-3" role="alert">{t(error)}</div>}

        <button className="btn primary mt-4" type="submit" disabled={submitting || !username || !password} style={{ width: '100%' }}>
          {submitting ? t('auth.loggingIn') : t('auth.login')}
        </button>

        {connections.length > 0 && (
          <div className="mt-4">
            <div className="text-muted text-sm" style={{ textAlign: 'center' }}>
              {t('auth.orFederated')}
            </div>
            {connections.map((connection) => (
              <button
                className="btn mt-3"
                key={connection.connection_id}
                onClick={() => void onEnterpriseLogin(connection)}
                type="button"
                disabled={submitting}
                style={{ width: '100%' }}
              >
                {t('auth.signInWith', { name: connection.name })}
              </button>
            ))}
          </div>
        )}

        <div className="mt-4" style={{ textAlign: 'center' }}>
          <button type="button" className="btn ghost sm" onClick={() => { window.location.href = getDocsEntryPath(i18n.language); }}>
            {t('docs.entry')}
          </button>
        </div>
      </form>
    </div>
  );
}
