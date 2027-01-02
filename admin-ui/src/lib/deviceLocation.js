function validCoordinates(latitude, longitude) {
  return Number.isFinite(latitude) && Math.abs(latitude) <= 90
    && Number.isFinite(longitude) && Math.abs(longitude) <= 180
}

export function formatDeviceCoordinates(latitude, longitude) {
  return validCoordinates(latitude, longitude) ? `${latitude.toFixed(5)}, ${longitude.toFixed(5)}` : ''
}

export function buildMapsUrl(latitude, longitude) {
  if (!validCoordinates(latitude, longitude)) return ''
  return `https://www.google.com/maps/search/?api=1&query=${encodeURIComponent(`${latitude},${longitude}`)}`
}

// One key per 0.1° cell, shared by active sessions and recent logins.
export function deviceArea({ deviceLatitude, deviceLongitude }) {
  if (!validCoordinates(deviceLatitude, deviceLongitude)) return null
  return {
    latitudeTenths: Math.round(deviceLatitude * 10),
    longitudeTenths: Math.round(deviceLongitude * 10)
  }
}
