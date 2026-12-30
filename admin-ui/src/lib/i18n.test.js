import { languageOptions, normalizeLocale, translate, translationCatalog } from '@/lib/i18n'

describe('i18n catalog', () => {
  const locales = 'fr de es pt-PT pt-BR ja zh pl uk fi sv it el nl bg hr cs da et hu ga lv lt mt ro sk sl'.split(' ')

  it.each([
    ['ja-JP', 'ja'], ['JA_jp', 'ja'], ['zh-CN', 'zh'], ['zh-SG', 'zh'], ['zh-MO', 'zh'],
    ['zh-Hans', 'zh'], ['zh-TW', 'zh'], ['zh-Hant-HK', 'zh'], ['yue', 'zh'], ['YUE_HK', 'zh'],
    ['pt-BR', 'pt-BR'], ['pt', 'pt-PT'], ['jargon', 'en'], ['zhx', 'en'], ['unknown', 'en']
  ])('normalizes %s to %s', (input, expected) => {
    expect(normalizeLocale(input)).toBe(expected)
  })

  it('keeps the language menu and available catalogs in sync', () => {
    expect([...languageOptions].sort()).toEqual(Object.keys(translationCatalog).sort())
    expect([...languageOptions].sort()).toEqual(['en', ...locales].sort())
  })

  it.each(locales)('ships a complete %s catalog with matching interpolation tokens', (locale) => {
    expect(languageOptions).toContain(locale)
    expect(normalizeLocale(locale)).toBe(locale)
    expect(normalizeLocale(`${locale}-XX`)).toBe(locale)
    const catalog = translationCatalog[locale]
    const english = translationCatalog.en
    expect(Object.keys(catalog)).toEqual(Object.keys(english))
    const tokens = (text) => (text.match(/\{\w+\}/g) || []).sort()
    const invalid = Object.entries(english).filter(([key, text]) => {
      const value = catalog[key]
      return !value?.trim() || tokens(value).join() !== tokens(text).join()
    })
    expect(invalid).toEqual([])
    expect(catalog['auth.signIn']).not.toBe(english['auth.signIn'])
    expect(translate(locale, 'app.version', { version: '1.2.3' })).toContain('1.2.3')
  })

  it('defines the critical UI labels for every supported locale', () => {
    const criticalKeys = [
      'security.classicalTls',
      'auth.title',
      'auth.signIn',
      'auth.openRegister',
      'hero.refresh',
      'hero.security',
      'hero.signOut',
      'workspace.user',
      'workspace.admin',
      'hero.language',
      'setup.title',
      'setup.step1Title',
      'preferences.editLayout',
      'preferences.showQuickSetup',
      'preferences.dragSection',
      'destination.title',
      'destination.provider',
      'destination.dialogCopy',
      'destination.saveAndAuthenticate',
      'destinationPreset.gmail.description',
      'destinationPreset.outlook.description',
      'gmail.title',
      'googleSetup.title',
      'userPolling.title',
      'system.title',
      'emailAccounts.title',
      'emailAccounts.add',
      'emailAccounts.testConnection',
      'emailAccount.edit',
      'emailAccount.delete',
      'users.title',
      'users.create',
      'users.accountSection',
      'users.destinationSection',
      'users.mailFetchersSection',
      'authSecurity.sectionTitle',
      'authSecurity.editTitle',
      'authSecurity.failedAttempts',
      'authSecurity.registrationChallengeMode',
      'notifications.authSecuritySettingsUpdated',
      'notifications.authSecuritySettingsReset',
      'notifications.newSessionDetected',
      'errors.saveAuthSecuritySettings',
      'common.enabled',
      'common.disabled',
      'password.title',
      'password.change',
      'passkey.title',
      'passkey.register',
      'common.copyError',
      'common.oauthRefreshTokenMissingError',
      'common.dismissNotification',
      'common.focusSection',
      'dialogs.unsavedChanges',
      'auth.challengeLoading',
      'auth.challengeAnswerLabel',
      'auth.challengeHelp',
      'auth.altchaTitle',
      'auth.altchaCopy',
      'auth.altchaHelp',
      'auth.altchaSolveError',
      'auth.captchaVerify',
      'auth.captchaReverify',
      'auth.captchaReset',
      'auth.captchaSolving',
      'auth.captchaVerified',
      'auth.externalCaptchaHelp',
      'auth.externalCaptchaLoadError',
      'auth.sessionExpired',
      'remote.signIn',
      'remote.runMyPoll',
      'remote.sourceCount',
      'remote.remoteRateLimit',
      'remote.sourcesTitle',
      'remote.lastResult',
      'remote.processingProgress',
      'remote.processingBytesProgress',
      'remote.fetched',
      'remote.imported',
      'remote.duplicates',
      'remote.pause',
      'remote.stop',
      'remote.moveNext',
      'remote.retry',
      'pwa.title',
      'pwa.install',
      'pwa.chromeHint',
      'errors.loadRegistrationChallenge',
      'api.auth_login_blocked',
      'api.auth_registration_blocked',
      'api.registration_challenge_required',
      'api.registration_challenge_invalid',
      'api.registration_challenge_incorrect'
    ]

    languageOptions
      .filter((locale) => locale !== 'en')
      .forEach((locale) => {
        criticalKeys.forEach((key) => {
          expect(translationCatalog[locale]?.[key], `${locale} is missing ${key}`).toBeTruthy()
        })
      })
  })
})
