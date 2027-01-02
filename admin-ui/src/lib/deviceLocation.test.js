import { buildMapsUrl, formatDeviceCoordinates } from './deviceLocation'

describe('deviceLocation', () => {
  it('formats coordinates locally and uses only the coordinate pair in the fixed HTTPS destination', () => {
    expect(formatDeviceCoordinates(1.25, -2.5)).toBe('1.25000, -2.50000')
    expect(buildMapsUrl(1.25, -2.5)).toBe('https://www.google.com/maps/search/?api=1&query=1.25%2C-2.5')
    expect(formatDeviceCoordinates(0, 0)).toBe('0.00000, 0.00000')
    expect(buildMapsUrl(-90, 180)).toContain('query=-90%2C180')
  })

  it.each([[null, 1], [1, undefined], ['1', 2], [Infinity, 2], [0, NaN], [90.1, 0], [-91, 2], [0, 181], [0, -180.1]])(
    'rejects invalid coordinates %s and %s', (latitude, longitude) => {
      expect(formatDeviceCoordinates(latitude, longitude)).toBe('')
      expect(buildMapsUrl(latitude, longitude)).toBe('')
    }
  )
})
