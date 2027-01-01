import { readFileSync } from 'node:fs'
import { render, screen } from '@testing-library/react'
import SetupGuidePanel from './SetupGuidePanel'
import { translate } from '@/lib/i18n'
import { applyDocumentTheme } from '@/lib/themePreferences'

const t = (key, params) => translate('en', key, params)

describe('SetupGuidePanel', () => {
  it.each(['DARK_GREEN', 'DARK_BLUE', 'LIGHT_GREEN', 'LIGHT_BLUE'])('uses the %s surface and distinct step colors', (theme) => {
    // Vitest stubs CSS imports, so load the actual theme and component rules.
    const themeStyles = readFileSync('src/theme/global.css', 'utf8')
    const guideStyles = readFileSync(`${import.meta.dirname}/SetupGuidePanel.css`, 'utf8')
    applyDocumentTheme(theme)
    onTestFinished(() => {
      delete document.documentElement.dataset.theme
      delete document.documentElement.dataset.themeMode
      delete document.documentElement.dataset.themeVariant
    })
    const steps = ['pending', 'complete', 'error'].map((status) => ({
      title: status, description: 'Step details', status, targetId: status
    }))
    render(
      <>
        <style>{themeStyles + guideStyles}</style>
        <SetupGuidePanel steps={steps} t={t} />
      </>
    )

    const styles = screen.getAllByRole('link').map((link) => getComputedStyle(link))
    expect(styles[0].backgroundColor).toBe(styles[0].getPropertyValue('--surface-soft'))
    expect(new Set(styles.map((style) => style.backgroundColor)).size).toBe(3)
  })

  it('renders role-aware bootstrap guidance and live setup status', () => {
    render(
      <SetupGuidePanel
        collapsed={false}
        onFocusSection={vi.fn()}
        onPersistLayoutChange={vi.fn()}
        onToggleCollapse={vi.fn()}
        persistLayout={false}
        savingLayout={false}
        steps={[
          {
            title: '1. Secure your session',
            description: 'Change your password.',
            status: 'pending',
            targetId: 'password-panel-section'
          },
          {
            title: '2. Connect your destination mailbox',
            description: 'Ready to continue.',
            status: 'complete',
            targetId: 'destination-mailbox-section'
          },
          {
            title: '4. Complete provider OAuth',
            description: 'Bridge failed.',
            status: 'error',
            targetId: 'source-email-accounts-section'
          }
        ]}
        t={t}
      />
    )

    expect(screen.getByText('Quick Setup Guide')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /secure your session/i })).toHaveAttribute('href', '#password-panel-section')
    expect(screen.getByRole('link', { name: /connect your destination mailbox/i })).toHaveClass('setup-guide-complete')
    expect(screen.getByRole('link', { name: /complete provider oauth/i })).toHaveClass('setup-guide-error')
    expect(screen.queryByLabelText(/remember layout on this account/i)).not.toBeInTheDocument()
  })

  it('renders translated setup guide copy in portuguese', () => {
    render(
      <SetupGuidePanel
        collapsed={false}
        onFocusSection={vi.fn()}
        onPersistLayoutChange={vi.fn()}
        onToggleCollapse={vi.fn()}
        persistLayout={false}
        savingLayout={false}
        steps={[
          {
            title: translate('pt-PT', 'setup.step1Title'),
            description: translate('pt-PT', 'setup.step1Pending'),
            status: 'pending',
            targetId: 'password-panel-section'
          }
        ]}
        t={(key, params) => translate('pt-PT', key, params)}
      />
    )

    expect(screen.getByText('Guia rápido de configuração')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /1\. Proteja a sessão/i })).toBeInTheDocument()
    expect(screen.queryByLabelText('Memorizar disposição nesta conta')).not.toBeInTheDocument()
  })
})
