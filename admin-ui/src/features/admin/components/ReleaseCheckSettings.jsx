import { formatDate } from '@/lib/formatters'

function ReleaseCheckSettings({ checks, language, t }) {
  const { status, busy, configure, check } = checks
  return (
    <div className="detail-stack">
      <p className="section-copy" id="release-disclosure">{t('app.releaseDisclosure')}</p>
      <label className="checkbox-row">
        <input
          aria-describedby="release-disclosure"
          checked={status?.automatic === true}
          disabled={busy || status?.automatic == null}
          onChange={event => configure(event.target.checked)}
          type="checkbox"
        />
        {t('app.automaticChecks')}
      </label>
      <div className="action-row">
        <button aria-describedby="release-disclosure" className="secondary" disabled={busy} onClick={check} type="button">
          {t('app.checkUpdates')}
        </button>
        <span role="status">
          {busy ? t('common.refreshingSection') : status?.unavailable ? t('common.unavailable') : status?.latestVersion && (
            <a href={status.releaseUrl} rel="noopener noreferrer" target="_blank"
               title={t('app.updateAvailable', { version: status.latestVersion })}>
              {t('app.latestRelease', { version: status.latestVersion })} · {formatDate(status.checkedAt, language)} ↗
            </a>
          )}
        </span>
      </div>
    </div>
  )
}

export default ReleaseCheckSettings
