import { isNewerRelease, parseReleaseStatus } from './releaseUpdate'

describe('release updates', () => {
  const now = Date.parse('2026-03-30T12:00:00Z')
  const payload = {
    automatic: false, latestVersion: '1.2.3', checkedAt: new Date(now).toISOString(),
    releaseUrl: 'https://example.test/other'
  }

  it.each([
    ['2.0.0', '1.9.9', false], ['1.5.0', '1.4.99', false], ['1.5.0', '1.5.0', false],
    ['1.5.9', '1.5.10', true], ['1.9.9', '1.10.0', true], ['1.9.9', '2.0.0', true],
    ['1.2', '1.2.3', false], ['1.2.3', '2.0.0-rc', false]
  ])('compares %s with %s in order', (current, candidate, newer) => {
    expect(isNewerRelease(current, candidate)).toBe(newer)
  })

  it('only constructs links from a fresh stable version and the fixed repository', () => {
    expect(parseReleaseStatus(payload, now).releaseUrl).toBe('https://github.com/tdferreira/inboxbridge/releases/tag/v1.2.3')
    expect(parseReleaseStatus(payload, now + 86400000).unavailable).toBe(true)
    expect(parseReleaseStatus(payload, now - 1).unavailable).toBe(true)
    expect(parseReleaseStatus({ ...payload, checkedAt: 'invalid' }, now).unavailable).toBe(true)
    expect(parseReleaseStatus({ automatic: true, retryAt: payload.checkedAt }, now).unavailable).toBe(true)
    expect(() => parseReleaseStatus({ automatic: 'true' })).toThrow()
    for (const latestVersion of ['v1.2.3', '1.2.3/', '1.2.3\n', '01.2.3', '9007199254740993.0.0', ['1.2.3']]) {
      expect(parseReleaseStatus({ ...payload, latestVersion }, now).releaseUrl).toBeUndefined()
    }
  })
})
