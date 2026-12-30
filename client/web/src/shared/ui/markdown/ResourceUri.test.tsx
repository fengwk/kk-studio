import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fetchFile } from '@/shared/api/resource-service'
import { MarkdownRenderer } from '@/shared/ui/markdown/MarkdownRenderer'
import { ResourceUriText } from '@/shared/ui/markdown/ResourceUriText'
import { setLocale } from '@/shared/i18n'

vi.mock('@/shared/api/resource-service', () => ({
  fetchFile: vi.fn(),
}))

const RESOURCE_ID = '12345678-1234-1234-1234-123456789abc'
const RESOURCE_URI = `resource://files/${RESOURCE_ID}`

beforeEach(() => {
  setLocale('en-US')
  vi.mocked(fetchFile).mockReset()
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('resource URI markdown', () => {
  it('renders a resource link as same-origin preview and download actions, never as navigation', async () => {
    vi.mocked(fetchFile)
      .mockResolvedValueOnce(new Blob(['preview'], { type: 'text/plain' }))
      .mockResolvedValueOnce(new Blob(['download'], { type: 'image/png' }))
    const createObjectURL = vi.fn(() => 'blob:resource-download')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', {
      ...URL,
      createObjectURL,
      revokeObjectURL,
    })
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)

    render(
      <MarkdownRenderer content={`[notes](${RESOURCE_URI})`} />,
    )

    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Preview' }))
    expect(await screen.findByText('preview')).toBeInTheDocument()
    expect(fetchFile).toHaveBeenCalledWith(RESOURCE_ID, false, expect.any(AbortSignal))

    fireEvent.click(screen.getByRole('button', { name: 'Download' }))
    await waitFor(() => expect(clickSpy).toHaveBeenCalledOnce())
    expect(fetchFile).toHaveBeenNthCalledWith(2, RESOURCE_ID, true, expect.any(AbortSignal))
    const anchor = clickSpy.mock.instances[0] as HTMLAnchorElement
    expect(anchor.href).toBe('blob:resource-download')
    expect(anchor.download).toBe('notes')
    await waitFor(() => expect(revokeObjectURL).toHaveBeenCalledWith('blob:resource-download'))
  })

  it('shows loading until text decoding settles, then reports a decoding failure', async () => {
    const blob = new Blob([], { type: 'text/plain' })
    let reject!: (error: Error) => void
    vi.spyOn(blob, 'text').mockReturnValue(new Promise((_resolve, fail) => { reject = fail }))
    vi.mocked(fetchFile).mockResolvedValue(blob)
    render(<MarkdownRenderer content={`[notes](${RESOURCE_URI})`} />)
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Preview' })) })
    expect(screen.getByRole('status')).toHaveTextContent('Loading resource')
    await act(async () => reject(new Error('Read failed')))
    expect(screen.getByRole('status')).toHaveTextContent('Resource could not be loaded')
  })

  it('aborts a pending download on unmount without opening the late result', async () => {
    let resolve!: (blob: Blob) => void
    vi.mocked(fetchFile).mockReturnValue(new Promise(settle => { resolve = settle }))
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const view = render(<MarkdownRenderer content={`[notes](${RESOURCE_URI})`} />)
    fireEvent.click(screen.getByRole('button', { name: 'Download' }))
    const signal = vi.mocked(fetchFile).mock.calls[0]?.[2]
    view.unmount()
    expect(signal?.aborted).toBe(true)
    await act(async () => resolve(new Blob(['late'])))
    expect(click).not.toHaveBeenCalled()
  })

  it('resolves resource references embedded in tool output without displaying the credential', async () => {
    vi.mocked(fetchFile).mockResolvedValueOnce(new Blob(['tool output'], { type: 'text/plain' }))
    const view = render(
      <ResourceUriText text={`Attached resource: ${RESOURCE_URI}, available.`} />,
    )

    expect(view.container.textContent).not.toContain(RESOURCE_ID)
    expect(view.container.textContent).toContain('Attached resource:')
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Preview' }))
    expect(await screen.findByText('tool output')).toBeInTheDocument()
    expect(fetchFile).toHaveBeenCalledWith(RESOURCE_ID, false, expect.any(AbortSignal))
  })

  it('revokes an inline image object URL when its markdown is unmounted', async () => {
    vi.mocked(fetchFile).mockResolvedValueOnce(new Blob(['image'], { type: 'image/png' }))
    const createObjectURL = vi.fn(() => 'blob:resource-preview')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', {
      ...URL,
      createObjectURL,
      revokeObjectURL,
    })
    const view = render(
      <MarkdownRenderer content={`![diagram](${RESOURCE_URI})`} />,
    )

    expect(await screen.findByRole('img', { name: 'diagram' })).toHaveAttribute('src', 'blob:resource-preview')
    expect(fetchFile).toHaveBeenCalledWith(RESOURCE_ID, false, expect.any(AbortSignal))
    view.unmount()
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:resource-preview')
  })

  it('revokes an image URL when its resource URI changes', async () => {
    const nextResourceId = '22345678-1234-1234-1234-123456789abc'
    vi.mocked(fetchFile)
      .mockResolvedValueOnce(new Blob(['first'], { type: 'image/png' }))
      .mockResolvedValueOnce(new Blob(['second'], { type: 'image/png' }))
    const createObjectURL = vi.fn()
      .mockReturnValueOnce('blob:first-resource')
      .mockReturnValueOnce('blob:second-resource')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', {
      ...URL,
      createObjectURL,
      revokeObjectURL,
    })
    const renderImage = (resourceId: string) => (
      <MarkdownRenderer content={`![diagram](resource://files/${resourceId})`} />
    )
    const view = render(renderImage(RESOURCE_ID))
    expect(await screen.findByRole('img', { name: 'diagram' })).toHaveAttribute('src', 'blob:first-resource')

    view.rerender(renderImage(nextResourceId))

    expect(await screen.findByRole('img', { name: 'diagram' })).toHaveAttribute('src', 'blob:second-resource')
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:first-resource')
    view.unmount()
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:second-resource')
  })

  it('renders unknown resource schemes as inert text', () => {
    render(<MarkdownRenderer content="[unsafe](resource:untrusted)" />)
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    expect(screen.getByText(/unsafe.*Resource is unavailable/)).toBeInTheDocument()
    expect(fetchFile).not.toHaveBeenCalled()
  })
})
