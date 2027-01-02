import { useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import ModalDialog from '@/shared/components/ModalDialog'
import { secureFetch } from '@/lib/api'

function ResolvePlaces({ areas, onPlace, t }) {
  const [confirming, setConfirming] = useState(false)
  const [running, setRunning] = useState(false)
  const [failed, setFailed] = useState(false)
  const pending = useRef(null)
  const action = t('sessions.resolvePlaces')
  const cancel = () => setConfirming(false)

  useEffect(() => () => pending.current?.abort(), [])

  async function resolve() {
    if (pending.current) return
    const controller = new AbortController()
    pending.current = controller
    setConfirming(false)
    setRunning(true)
    setFailed(false)
    try {
      // Only process the confirmed snapshot. Stop on failure or cancellation, never retry silently.
      for (const [key, area] of areas) {
        if (controller.signal.aborted) return
        const response = await secureFetch('/api/account/sessions/place', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          redirect: 'error',
          signal: controller.signal,
          body: JSON.stringify({ consent: true, ...area })
        })
        const result = response.ok && await response.json()
        if (!result?.place) {
          setFailed(true)
          return
        }
        if (!controller.signal.aborted) onPlace(key, result.place)
      }
    } catch {
      if (!controller.signal.aborted) setFailed(true)
    } finally {
      pending.current = null
      setRunning(false)
    }
  }

  return (
    <>
      {failed && <span role="alert">{t('sessions.placesFailed')}</span>}
      <button className="secondary session-device-location-link" onClick={running ? () => pending.current?.abort() : () => setConfirming(true)} type="button">
        {running ? `${t('common.cancel')} (${action})` : action}
      </button>
      {confirming && createPortal(
        <ModalDialog closeLabel={t('common.closeDialog')} onClose={cancel} title={action}>
          <p className="section-copy">{t('sessions.placesDisclosure', { count: areas.size })}</p>
          <div className="action-row">
            <button autoFocus className="secondary" onClick={cancel} type="button">{t('common.cancel')}</button>
            <button className="primary" onClick={resolve} type="button">{action}</button>
          </div>
        </ModalDialog>,
        document.body
      )}
    </>
  )
}

export default ResolvePlaces
