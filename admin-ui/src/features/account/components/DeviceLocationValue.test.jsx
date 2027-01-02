import { fireEvent, render, screen, within } from '@testing-library/react'
import { translate } from '@/lib/i18n'
import DeviceLocationValue from './DeviceLocationValue'

const t = (key, params) => translate('en', key, params)
const sample = { latitude: 1.25, longitude: -2.5, t }
function requestMap() {
  fireEvent.click(screen.getByRole('button', { name: 'Open in Google Maps' }))
  return screen.getByRole('dialog')
}

describe('DeviceLocationValue', () => {
  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn())
    vi.stubGlobal('open', vi.fn())
  })

  it('renders locally without a navigable URL and asks again after every cancellation or confirmation', () => {
    render(<DeviceLocationValue {...sample} fallbackLabel="1.25, -2.5 (±10 m)" />)
    expect(screen.getByText('1.25, -2.5 (±10 m)')).toBeInTheDocument()
    expect(fetch).not.toHaveBeenCalled()
    expect(document.querySelector('[href*="google.com"]')).toBeNull()
    const dialog = requestMap()
    expect(dialog).toHaveTextContent('1.25, -2.5')
    expect(dialog).toHaveTextContent('IP address')
    expect(document.querySelector('[href*="google.com"]')).toBeNull()
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }))
    fireEvent.keyDown(requestMap(), { key: 'Escape' })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(window.open).not.toHaveBeenCalled()
    fireEvent.click(within(requestMap()).getByRole('button', { name: 'Open in Google Maps' }))
    expect(window.open).toHaveBeenCalledExactlyOnceWith(
      'https://www.google.com/maps/search/?api=1&query=1.25%2C-2.5', '_blank', 'noopener,noreferrer'
    )
    expect(screen.queryByRole('dialog')).toBeNull()
    requestMap()
    expect(window.open).toHaveBeenCalledTimes(1)
    expect(fetch).not.toHaveBeenCalled()
  })

  it('invalidates an open confirmation when the session coordinates change', () => {
    const { rerender } = render(<DeviceLocationValue {...sample} />)
    expect(screen.getByText('1.25000, -2.50000')).toBeInTheDocument()
    requestMap()
    rerender(<DeviceLocationValue {...sample} longitude={0} />)
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(window.open).not.toHaveBeenCalled()
    expect(fetch).not.toHaveBeenCalled()
  })

  it('keeps the stored label without offering to share invalid coordinates', () => {
    render(<DeviceLocationValue {...sample} latitude={null} fallbackLabel="Shared from device" />)
    expect(screen.getByText('Shared from device')).toBeInTheDocument()
    expect(screen.queryByRole('button')).toBeNull()
    expect(fetch).not.toHaveBeenCalled()
  })
})
