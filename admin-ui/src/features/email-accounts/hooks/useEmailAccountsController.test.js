import { act, renderHook, waitFor } from '@testing-library/react'
import { DEFAULT_EMAIL_ACCOUNT_FORM, applyEmailAccountPreset } from '@/lib/sourceEmailAccountForm'
import { useEmailAccountsController } from './useEmailAccountsController'

function createEmailAccount(overrides = {}) {
  return {
    emailAccountId: 'account-1',
    username: 'owner@example.com',
    authMethod: 'PASSWORD',
    password: 'secret',
    oauthProvider: 'NONE',
    host: 'imap.example.com',
    port: '993',
    connectionSecurity: 'SSL_TLS',
    folders: ['INBOX'],
    markReadAfterPoll: false,
    postPollAction: 'NONE',
    postPollTargetFolder: '',
    ...overrides
  }
}

describe('useEmailAccountsController', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  function renderController(overrides = {}) {
    const withPending = vi.fn(async (_key, action) => action())
    const pushNotification = vi.fn()
    const t = vi.fn((key, params = {}) => {
      if (key === 'emailAccounts.duplicateId') {
        return `Duplicate id: ${params.emailAccountId}`
      }
      return key
    })
    const errorText = vi.fn((key) => key)
    const loadAppData = vi.fn()

    const initialProps = {
      activeBatchPollSourceIds: [],
      authOptions: { sourceOAuthProviders: ['GOOGLE', 'MICROSOFT'] },
      errorText,
      isPending: () => false,
      language: 'en',
      loadAppData,
      pushNotification,
      refreshSectionData: vi.fn(),
      sessionUsername: 'owner@example.com',
      systemDashboardEmailAccounts: [],
      t,
      withPending,
      ...overrides
    }
    const hook = renderHook((props) => useEmailAccountsController(props), { initialProps })

    return {
      ...hook,
      initialProps,
      errorText,
      loadAppData,
      pushNotification,
      t,
      withPending
    }
  }

  it.each([null, true])('loads inherited or enabled IDLE policy and saves cleared durations (%s)', async (override) => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => ({
      idleSafetyPollingEnabledOverride: override, idleSafetyPollIntervalOverride: null,
      idleRenewalIntervalOverride: null, fetchWindowOverride: null
    }) })
    try {
      const { result } = renderController()
      await act(async () => result.current.openFetcherPollingDialog({ emailAccountId: 'idle-source', fetchMode: 'IDLE' }))
      expect(result.current.fetcherPollingForm.idleSafetyPollingMode).toBe(override == null ? 'DEFAULT' : 'ENABLED')
      for (const value of [undefined, '', ' PT15M ']) {
        await act(async () => result.current.openFetcherPollingDialog({ emailAccountId: 'idle-source', fetchMode: 'IDLE' }))
        act(() => result.current.handleFetcherPollingFormChange(current => ({ ...current,
          idleSafetyPollIntervalOverride: value, idleRenewalIntervalOverride: value ? ' PT10M ' : value,
          fetchWindowOverride: '50'
        })))
        await act(async () => result.current.saveFetcherPollingSettings({ preventDefault: vi.fn() }))
        expect(JSON.parse(global.fetch.mock.lastCall[1].body)).toEqual(expect.objectContaining({
          idleSafetyPollIntervalOverride: value ? 'PT15M' : null,
          idleRenewalIntervalOverride: value ? 'PT10M' : null, fetchWindowOverride: 50
        }))
      }
    } finally { global.fetch = originalFetch }
  })

  it('loads and saves a per-mailbox IDLE policy without losing inheritance', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => ({
      pollEnabledOverride: null, fetchWindowOverride: null,
      baseIdleSafetyPollingEnabled: true, idleSafetyPollingEnabledOverride: false, effectiveIdleSafetyPollingEnabled: false, idleSafetyPollIntervalOverride: "PT15M", idleRenewalIntervalOverride: "PT10M"
    }) })
    try {
      const { result } = renderController()
      await act(async () => result.current.openFetcherPollingDialog({ emailAccountId: 'idle-source', fetchMode: 'IDLE' }))
      expect(result.current.fetcherPollingForm.idleSafetyPollingMode).toBe('DISABLED')
      expect(result.current.fetcherPollingForm.idleRenewalIntervalOverride).toBe('PT10M')
      await act(async () => result.current.saveFetcherPollingSettings({ preventDefault: vi.fn() }))
      expect(JSON.parse(global.fetch.mock.calls[1][1].body)).toEqual(expect.objectContaining({ idleSafetyPollingEnabledOverride: false, idleSafetyPollIntervalOverride: 'PT15M', idleRenewalIntervalOverride: 'PT10M' }))
      await act(async () => result.current.openFetcherPollingDialog({ emailAccountId: 'idle-source', fetchMode: 'IDLE' }))
      act(() => result.current.handleFetcherPollingFormChange((current) => ({ ...current, idleSafetyPollingMode: 'DEFAULT' })))
      await act(async () => result.current.saveFetcherPollingSettings({ preventDefault: vi.fn() }))
      expect(JSON.parse(global.fetch.mock.lastCall[1].body).idleSafetyPollingEnabledOverride).toBe(null)
    } finally { global.fetch = originalFetch }
  })

  it('resets the form when opening the add email account dialog', () => {
    const { result } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'stale-id',
        authMethod: 'OAUTH2',
        oauthProvider: 'GOOGLE'
      })
    })

    act(() => {
      result.current.openAddFetcherDialog()
    })

    expect(result.current.showFetcherDialog).toBe(true)
    expect(result.current.emailAccountForm).toEqual(DEFAULT_EMAIL_ACCOUNT_FORM)
    expect(result.current.emailAccountDuplicateError).toBe('')
  })

  it('loads visible email accounts in sorted order and hydrates the edit form', () => {
    const { result } = renderController()
    const ownAccount = createEmailAccount({ emailAccountId: 'zeta', username: 'owner@example.com' })
    const otherAccount = createEmailAccount({ emailAccountId: 'alpha', username: 'other@example.com' })

    act(() => {
      result.current.applyLoadedEmailAccounts([ownAccount, otherAccount])
    })

    expect(result.current.visibleFetchers.map((fetcher) => fetcher.emailAccountId)).toEqual(['alpha', 'zeta'])

    act(() => {
      result.current.editEmailAccount(ownAccount)
    })

    expect(result.current.showFetcherDialog).toBe(true)
    expect(result.current.emailAccountForm).toEqual(expect.objectContaining({
      emailAccountId: 'zeta',
      originalEmailAccountId: 'zeta',
      username: 'owner@example.com'
    }))
  })

  it('applies provider presets through the normalized email-account form contract', () => {
    const { result } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange(DEFAULT_EMAIL_ACCOUNT_FORM)
    })

    act(() => {
      result.current.applyEmailAccountPreset('gmail')
    })

    expect(result.current.emailAccountForm).toEqual(
      applyEmailAccountPreset(DEFAULT_EMAIL_ACCOUNT_FORM, 'gmail', {
        sourceOAuthProviders: ['GOOGLE', 'MICROSOFT']
      })
    )
  })

  it('stores duplicate email-account notifications as translation descriptors', async () => {
    const { result, pushNotification } = renderController()

    act(() => {
      result.current.applyLoadedEmailAccounts([createEmailAccount({ emailAccountId: 'account-1' })])
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        originalEmailAccountId: '',
        emailAccountId: 'account-1'
      })
    })

    await act(async () => {
      await result.current.saveEmailAccount({ preventDefault: vi.fn() })
    })

    expect(pushNotification).toHaveBeenCalledWith(expect.objectContaining({
      message: expect.objectContaining({
        key: 'emailAccounts.duplicateId',
        kind: 'translation',
        params: { emailAccountId: 'account-1' }
      }),
      tone: 'error'
    }))
  })

  it('loads source folders after a successful IMAP connection test', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({
          message: 'Connection test succeeded.',
          protocol: 'IMAP',
          host: 'imap.example.com',
          port: 993,
          tls: true,
          authMethod: 'PASSWORD',
          oauthProvider: 'NONE',
          authenticated: true,
          folder: 'INBOX',
          folderAccessible: true
        })
      })
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ folders: ['INBOX', 'Archive'] })
      })

    const { result } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      await result.current.testEmailAccountConnection()
    })

    expect(global.fetch).toHaveBeenNthCalledWith(1, '/api/app/email-accounts/test-connection', expect.objectContaining({ method: 'POST' }))
    await waitFor(() => {
      expect(global.fetch).toHaveBeenNthCalledWith(2, '/api/app/email-accounts/folders', expect.objectContaining({ method: 'POST' }))
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    })

    global.fetch = originalFetch
  })

  it('prefills all detected spam and junk source folders after folder discovery', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({
          message: 'Connection test succeeded.',
          protocol: 'IMAP',
          host: 'imap.example.com',
          port: 993,
          tls: true,
          authMethod: 'PASSWORD',
          oauthProvider: 'NONE',
          authenticated: true,
          folder: 'INBOX',
          folderAccessible: true
        })
      })
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({
          folders: ['INBOX', 'Spam', 'Junk', 'Archive'],
          suggestedSpamJunkFolder: 'Spam',
          suggestedSpamJunkFolders: ['Spam', 'Junk']
        })
      })

    const { result } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      await result.current.testEmailAccountConnection()
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Spam', 'Junk', 'Archive'])
      expect(result.current.emailAccountForm.spamJunkSourceFolder).toBe('Spam, Junk')
    })

    global.fetch = originalFetch
  })

  it('loads real Gmail label options when opening the source dialog for a Gmail destination', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => [
        { id: 'Label_Projects', name: 'Imported/Projects', type: 'user' },
        { id: 'SPAM', name: 'Spam', type: 'system' }
      ]
    })

    const { result } = renderController({
      destinationConfig: { provider: 'GMAIL_API' }
    })

    act(() => {
      result.current.openAddFetcherDialog()
    })

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalledWith('/api/app/destination-config/gmail-labels')
      expect(result.current.gmailLabelOptions).toEqual([
        { id: 'Label_Projects', name: 'Imported/Projects', type: 'user' },
        { id: 'SPAM', name: 'Spam', type: 'system' }
      ])
    })

    global.fetch = originalFetch
  })

  it.each([
    ['a picked default label', { customLabel: 'Label_161' }, 1],
    ['a picked folder label', { folderLabelMappings: 'News=Label_161' }, 1],
    ['only typed labels', { customLabel: 'Typed/Name' }, 0]
  ])('loads Gmail label names for a source list with %s', async (_case, labels, requests) => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => [{ id: 'Label_161', name: 'Family/Mail' }] })
    const { result } = renderController({ destinationConfig: { provider: 'GMAIL_API' } })

    await act(async () => {
      result.current.applyLoadedEmailAccounts([{ emailAccountId: 'family-source', ...labels }])
    })

    expect(global.fetch).toHaveBeenCalledTimes(requests)
    expect(result.current.gmailLabelOptions).toHaveLength(requests)

    global.fetch = originalFetch
  })

  it('keeps known label names when the dialog cannot refresh them', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => [{ id: 'Label_161', name: 'Old name' }] })
    const { result } = renderController({ destinationConfig: { provider: 'GMAIL_API' } })
    await act(async () => {
      result.current.applyLoadedEmailAccounts([{ emailAccountId: 'family-source', customLabel: 'Label_161' }])
    })

    global.fetch.mockResolvedValue({ ok: true, json: async () => [{ id: 'Label_161', name: 'New name' }] })
    await act(async () => result.current.openAddFetcherDialog())
    await act(async () => result.current.closeFetcherDialog())
    expect(result.current.gmailLabelOptions).toEqual([{ id: 'Label_161', name: 'New name' }])

    global.fetch.mockRejectedValue(new Error('offline'))
    await act(async () => result.current.openAddFetcherDialog())
    expect(result.current.gmailLabelOptions).toEqual([{ id: 'Label_161', name: 'New name' }])

    global.fetch = originalFetch
  })

  it('never shows label names of an earlier user', async () => {
    const originalFetch = global.fetch
    const answers = []
    global.fetch = vi.fn(() => new Promise((resolve) => answers.push(
      (name) => resolve({ ok: true, json: async () => [{ id: 'Label_161', name }] })
    )))
    const { initialProps, rerender, result } = renderController({ destinationConfig: { provider: 'GMAIL_API' } })
    await act(async () => {
      result.current.applyLoadedEmailAccounts([{ emailAccountId: 'family-source', customLabel: 'Label_161' }])
    })
    await act(async () => answers[0]('First user'))
    expect(result.current.gmailLabelOptions).toEqual([{ id: 'Label_161', name: 'First user' }])

    await act(async () => result.current.openAddFetcherDialog())
    await act(async () => rerender({ ...initialProps, sessionUsername: 'second@example.com' }))
    expect(result.current.gmailLabelOptions).toEqual([])

    await act(async () => answers[2]('Second user'))
    await act(async () => answers[1]('Late answer for first user'))
    expect(result.current.gmailLabelOptions).toEqual([{ id: 'Label_161', name: 'Second user' }])

    await act(async () => rerender({ ...initialProps, sessionUsername: undefined }))
    expect(result.current.gmailLabelOptions).toEqual([])

    global.fetch = originalFetch
  })

  it('does not load Gmail labels for non-Gmail destinations', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
    const { result } = renderController({
      destinationMeta: { provider: 'GENERIC_IMAP' }
    })

    act(() => {
      result.current.openAddFetcherDialog()
    })

    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(global.fetch).not.toHaveBeenCalled()
    expect(result.current.gmailLabelOptions).toEqual([])

    global.fetch = originalFetch
  })

  it('auto-enables TLS after the connection test verifies a secure endpoint', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({
          message: 'Connection test succeeded over TLS.',
          protocol: 'IMAP',
          host: 'imap.example.com',
          port: 993,
          tls: true,
          tlsAvailable: true,
          tlsRecommended: true,
          recommendedTlsPort: 993,
          authMethod: 'PASSWORD',
          oauthProvider: 'NONE',
          authenticated: true,
          folder: 'INBOX',
          folderAccessible: true
        })
      })
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ folders: ['INBOX', 'Archive'] })
      })

    const { result, pushNotification } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        port: 143,
        tls: false,
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      await result.current.testEmailAccountConnection()
    })

    expect(result.current.emailAccountForm.tls).toBe(true)
    expect(result.current.emailAccountForm.port).toBe(993)
    expect(result.current.emailAccountTestResult.tlsRecommended).toBe(true)
    expect(pushNotification).not.toHaveBeenCalledWith(expect.objectContaining({
      message: 'Connection test succeeded over TLS.'
    }))

    global.fetch = originalFetch
  })

  it('keeps a successful connection test visible when folder loading later fails', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({
          message: 'Connection test succeeded.',
          protocol: 'IMAP',
          host: 'imap.example.com',
          port: 993,
          tls: true,
          authMethod: 'PASSWORD',
          oauthProvider: 'NONE',
          authenticated: true,
          folder: 'INBOX',
          folderAccessible: true
        })
      })
      .mockResolvedValueOnce({
        ok: false,
        status: 504,
        text: async () => JSON.stringify({
          code: 'bad_request',
          message: 'Unable to load mail account folders (504 Gateway Time-out)'
        }),
        json: async () => ({
          code: 'bad_request',
          message: 'Unable to load mail account folders (504 Gateway Time-out)'
        })
      })

    const { result, pushNotification } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      await result.current.testEmailAccountConnection()
    })

    expect(result.current.emailAccountTestResult).toEqual(expect.objectContaining({
      message: 'Connection test succeeded.',
      tone: 'success'
    }))

    await waitFor(() => {
      expect(result.current.emailAccountFolderLoadError).toBe('errors.loadMailFetcherFolders')
    })
    expect(pushNotification).not.toHaveBeenCalledWith(expect.objectContaining({
      tone: 'error'
    }))
    expect(result.current.emailAccountTestResult).toEqual(expect.objectContaining({
      message: 'Connection test succeeded.',
      tone: 'success'
    }))

    global.fetch = originalFetch
  })

  it('loads source folders when editing an existing IMAP account', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ folders: ['INBOX', 'Archive'] })
    })

    const { result } = renderController()
    const existingAccount = createEmailAccount({
      emailAccountId: 'fetcher-a',
      protocol: 'IMAP',
      folder: 'INBOX'
    })

    act(() => {
      result.current.editEmailAccount(existingAccount)
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    })
    expect(global.fetch).toHaveBeenCalledWith('/api/app/email-accounts/folders', expect.objectContaining({ method: 'POST' }))

    global.fetch = originalFetch
  })

  it('loads source folders when the folder field receives focus and the dialog still has no folder list', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ folders: ['INBOX', 'Archive'] })
    })

    const { result } = renderController()

    act(() => {
      result.current.openAddFetcherDialog()
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        protocol: 'IMAP',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      result.current.handleFolderInputFocus()
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    })
    expect(global.fetch).toHaveBeenCalledTimes(1)

    global.fetch = originalFetch
  })

  it('retries folder loading on later focus after an earlier edit-time fetch failed', async () => {
    const originalFetch = global.fetch
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-04-06T00:00:00Z'))
    global.fetch = vi.fn()
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ folders: ['INBOX', 'Archive'] })
      })

    const { result } = renderController()
    const existingAccount = createEmailAccount({
      emailAccountId: 'fetcher-a',
      protocol: 'IMAP',
      folder: 'INBOX'
    })

    await act(async () => {
      result.current.editEmailAccount(existingAccount)
      await Promise.resolve()
      await Promise.resolve()
    })

    expect(global.fetch).toHaveBeenCalledTimes(1)
    expect(result.current.emailAccountFolders).toEqual([])

    await act(async () => {
      vi.advanceTimersByTime(2_500)
      result.current.handleFolderInputFocus()
      await Promise.resolve()
      await Promise.resolve()
    })

    expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    expect(global.fetch).toHaveBeenCalledTimes(2)

    vi.useRealTimers()
    global.fetch = originalFetch
  })

  it('does not refetch folders on repeated focus after they were already loaded, but does refetch after server settings change', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn()
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ folders: ['INBOX', 'Archive'] })
      })
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ folders: ['Projects', 'Sent'] })
      })

    const { result } = renderController()

    act(() => {
      result.current.openAddFetcherDialog()
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        protocol: 'IMAP',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      result.current.handleFolderInputFocus()
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    })

    act(() => {
      result.current.handleFolderInputFocus()
    })

    expect(global.fetch).toHaveBeenCalledTimes(1)

    act(() => {
      result.current.handleEmailAccountFormChange((current) => ({
        ...current,
        host: 'mail.changed.example.com'
      }))
    })

    await act(async () => {
      result.current.handleFolderInputFocus()
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['Projects', 'Sent'])
    })
    expect(global.fetch).toHaveBeenCalledTimes(2)

    global.fetch = originalFetch
  })

  it('uses first-letter typing as a fallback fetch trigger only while folders are still unknown', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ folders: ['INBOX', 'Archive'] })
    })

    const { result } = renderController()

    act(() => {
      result.current.openAddFetcherDialog()
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        protocol: 'IMAP',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret'
      })
    })

    await act(async () => {
      result.current.handleFolderInputActivity('I')
    })

    await waitFor(() => {
      expect(result.current.emailAccountFolders).toEqual(['INBOX', 'Archive'])
    })
    expect(global.fetch).toHaveBeenCalledTimes(1)

    act(() => {
      result.current.handleFolderInputActivity('In')
      result.current.handleFolderInputActivity('A')
    })

    expect(global.fetch).toHaveBeenCalledTimes(1)

    global.fetch = originalFetch
  })

  it('includes post-poll source actions in the save payload', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ emailAccountId: 'fetcher-a' })
    })

    const { result, loadAppData } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret',
        markReadAfterPoll: true,
        postPollAction: 'MOVE',
        postPollTargetFolder: 'Archive'
      })
    })

    await act(async () => {
      await result.current.saveEmailAccount({ preventDefault: vi.fn() })
    })

    const [, request] = global.fetch.mock.calls[0]
    expect(request.method).toBe('PUT')
    expect(JSON.parse(request.body)).toEqual(expect.objectContaining({
      markReadAfterPoll: true,
      postPollAction: 'MOVE',
      postPollTargetFolder: 'Archive'
    }))
    expect(loadAppData).toHaveBeenCalled()

    global.fetch = originalFetch
  })

  it('marks only the active batch-polled fetcher as loading', () => {
    const { result } = renderController({ activeBatchPollSourceIds: ['beta'] })

    act(() => {
      result.current.applyLoadedEmailAccounts([
        createEmailAccount({ emailAccountId: 'alpha' }),
        createEmailAccount({ emailAccountId: 'beta' })
      ])
    })

    expect(result.current.fetcherPollLoadingIds).toEqual(['beta'])
  })

  it('marks every running batch-polled fetcher as loading when multiple sources run in parallel', () => {
    const { result } = renderController({ activeBatchPollSourceIds: ['alpha', 'beta'] })

    act(() => {
      result.current.applyLoadedEmailAccounts([
        createEmailAccount({ emailAccountId: 'alpha' }),
        createEmailAccount({ emailAccountId: 'beta' }),
        createEmailAccount({ emailAccountId: 'gamma' })
      ])
    })

    expect(result.current.fetcherPollLoadingIds.slice().sort()).toEqual(['alpha', 'beta'])
  })

  it('ignores disabled fetchers when the active batch source matches them', () => {
    const { result } = renderController({
      activeBatchPollSourceIds: ['env-fetcher'],
      sessionUsername: 'admin',
      systemDashboardEmailAccounts: [
        createEmailAccount({ emailAccountId: 'env-fetcher', managementSource: 'ENVIRONMENT', enabled: false })
      ]
    })

    act(() => {
      result.current.applyLoadedEmailAccounts([
        createEmailAccount({ emailAccountId: 'db-fetcher' })
      ], [
        { id: 'env-fetcher', emailAccountId: 'env-fetcher', enabled: false, effectivePollEnabled: true, effectivePollInterval: '5m', effectiveFetchWindow: 50, protocol: 'IMAP', authMethod: 'PASSWORD', oauthProvider: 'NONE', host: 'imap.example.com', port: 993, tls: true, folder: 'INBOX', unreadOnly: false, customLabel: '', markReadAfterPoll: false, postPollAction: 'NONE', postPollTargetFolder: '', tokenStorageMode: 'PASSWORD', totalImportedMessages: 0, lastImportedAt: null, lastEvent: null, pollingState: null }
      ])
    })

    expect(result.current.fetcherPollLoadingIds).toEqual([])
  })

  it('toggles a database-backed fetcher enabled state through the save endpoint', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ emailAccountId: 'account-1', enabled: false })
    })

    const { result, loadAppData, pushNotification } = renderController()
    const fetcher = createEmailAccount({
      emailAccountId: 'account-1',
      enabled: true,
      protocol: 'IMAP',
      host: 'imap.example.com',
      port: 993,
      tls: true,
      username: 'owner@example.com',
      folder: 'INBOX',
      unreadOnly: false,
      customLabel: 'Inbox'
    })

    await act(async () => {
      await result.current.toggleEmailAccountEnabled(fetcher)
    })

    const [, request] = global.fetch.mock.calls[0]
    expect(request.method).toBe('PUT')
    expect(JSON.parse(request.body)).toEqual(expect.objectContaining({
      emailAccountId: 'account-1',
      originalEmailAccountId: 'account-1',
      enabled: false
    }))
    expect(loadAppData).toHaveBeenCalled()
    expect(pushNotification).toHaveBeenCalledWith(expect.objectContaining({
      message: expect.objectContaining({
        key: 'notifications.bridgeDisabled',
        kind: 'translation',
        params: { emailAccountId: 'account-1' }
      }),
      tone: 'success'
    }))

    global.fetch = originalFetch
  })

  it('can save an unvalidated email account with polling disabled', async () => {
    const originalFetch = global.fetch
    global.fetch = vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ emailAccountId: 'fetcher-a' })
    })

    const { result, loadAppData } = renderController()

    act(() => {
      result.current.handleEmailAccountFormChange({
        ...DEFAULT_EMAIL_ACCOUNT_FORM,
        emailAccountId: 'fetcher-a',
        host: 'imap.example.com',
        username: 'user@example.com',
        password: 'secret',
        enabled: true
      })
    })

    await act(async () => {
      await result.current.saveEmailAccountWithoutValidation()
    })

    const [, request] = global.fetch.mock.calls[0]
    expect(request.method).toBe('PUT')
    expect(JSON.parse(request.body)).toEqual(expect.objectContaining({
      emailAccountId: 'fetcher-a',
      enabled: false
    }))
    expect(loadAppData).toHaveBeenCalled()

    global.fetch = originalFetch
  })
})
