export const releasesUrl = 'https://github.com/tdferreira/inboxbridge/releases'
const versionPattern = /^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$/

function parseVersion(value) {
  const match = typeof value === 'string' && versionPattern.exec(value)
  return match ? match.slice(1).map(Number) : null
}

export function isNewerRelease(currentVersion, candidateVersion) {
  const current = parseVersion(currentVersion)
  const candidate = parseVersion(candidateVersion)
  if (!current || !candidate) return false
  for (let i = 0; i < current.length; i++) {
    if (candidate[i] !== current[i]) return candidate[i] > current[i]
  }
  return false
}

export function parseReleaseStatus(payload, now = Date.now()) {
  if (typeof payload?.automatic !== 'boolean') throw new Error('Invalid release settings')
  const { latestVersion, checkedAt, automatic, retryAt } = payload
  if (latestVersion == null && checkedAt == null) return { automatic, unavailable: Boolean(retryAt) }
  const timestamp = Date.parse(checkedAt)
  const expires = timestamp + 24 * 60 * 60 * 1000
  if (!parseVersion(latestVersion) || !Number.isFinite(timestamp) || timestamp > now || expires <= now) {
    return { automatic, unavailable: true }
  }
  // Never use a URL from a response or the legacy browser cache.
  return { latestVersion, automatic, checkedAt, expires, releaseUrl: `${releasesUrl}/tag/v${latestVersion}` }
}
