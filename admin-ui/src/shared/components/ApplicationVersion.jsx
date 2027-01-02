import { releasesUrl } from '@/lib/releaseUpdate'

export const applicationVersion = __INBOXBRIDGE_VERSION__

/** The embedded build number is available offline, including on both sign-in pages. */
function ApplicationVersion({ className = '', t }) {
  return (
    <p className={`application-version ${className}`.trim()}>
      {t('app.version', { version: applicationVersion })}{' '}
      <a href={releasesUrl} rel="noopener noreferrer" target="_blank">GitHub Releases ↗</a>
    </p>
  )
}

export default ApplicationVersion
