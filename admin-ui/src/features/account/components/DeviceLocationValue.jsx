import { useState } from 'react'
import { createPortal } from 'react-dom'
import ModalDialog from '@/shared/components/ModalDialog'
import { buildMapsUrl, formatDeviceCoordinates } from '@/lib/deviceLocation'

function MapConsent({ latitude, longitude, t }) {
  const [confirming, setConfirming] = useState(false)
  const cancel = () => setConfirming(false)
  const action = t('sessions.openInMaps')

  function openMap() {
    // Keep coordinates out of links and speculative navigations until the user agrees.
    const url = buildMapsUrl(latitude, longitude)
    setConfirming(false)
    if (url) window.open(url, '_blank', 'noopener,noreferrer')
  }

  return (
    <>
      <button className="secondary session-device-location-link" onClick={() => setConfirming(true)} type="button">
        {action}
      </button>
      {confirming && createPortal(
        <ModalDialog closeLabel={t('common.closeDialog')} onClose={cancel} title={action}>
          <p className="section-copy">{t('sessions.mapsDisclosure', { coordinates: `${latitude}, ${longitude}` })}</p>
          <div className="action-row">
            <button autoFocus className="secondary" onClick={cancel} type="button">{t('common.cancel')}</button>
            <button className="primary" onClick={openMap} type="button">{action}</button>
          </div>
        </ModalDialog>,
        document.body
      )}
    </>
  )
}

function DeviceLocationValue({ fallbackLabel = '', latitude, longitude, place, placeholderLabel = '', t }) {
  const coordinates = formatDeviceCoordinates(latitude, longitude)
  return (
    <span className="session-device-location">
      <span>{fallbackLabel || coordinates || placeholderLabel || t('sessions.deviceLocationUnavailable')}</span>
      {coordinates && place && <span>≈ {place}</span>}
      {coordinates && (
        // A refresh that replaces the sample must also invalidate the pending confirmation.
        <MapConsent key={`${latitude},${longitude}`} latitude={latitude} longitude={longitude} t={t} />
      )}
    </span>
  )
}

export default DeviceLocationValue
