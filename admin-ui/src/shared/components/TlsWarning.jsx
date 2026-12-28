import { useState, useSyncExternalStore } from 'react'
import { subscribeTlsStatus, usesClassicalTls } from '@/lib/tlsStatus'
import Banner from './Banner'

export default function TlsWarning({ t }) {
  const classical = useSyncExternalStore(subscribeTlsStatus, usesClassicalTls)
  return classical ? <ClassicalWarning t={t} /> : null
}

function ClassicalWarning({ t }) {
  const [dismissed, setDismissed] = useState(false)
  if (dismissed) return null
  return (
    <Banner tone="warning" dismissLabel={t('common.dismissNotification')} onDismiss={() => setDismissed(true)}>
      <span role="status">{t('security.classicalTls')}</span>
    </Banner>
  )
}
