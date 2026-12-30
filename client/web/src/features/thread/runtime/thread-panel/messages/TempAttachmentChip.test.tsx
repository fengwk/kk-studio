import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import * as tempFileApi from '@/platform/mux/tempFile'
import { TempFileError } from '@/platform/mux/tempFile'
import { ArchivedSpaceContext } from '../../archived-space-context'
import { TempAttachmentChip, TempAttachmentContext } from './TempAttachmentChip'

const RECEIPT_ID = '2004449425989131639'

function renderChip(overrides: { archived?: boolean; readArchive?: () => Promise<Blob | null> } = {}) {
  const target = {
    environmentId: '286349917998447377',
    daemonInstanceId: '22222222-2222-4222-8222-222222222222',
    daemonPublicKey: 'A'.repeat(43),
    p2p: null,
  }
  const events = {
    requestFileGrant: vi.fn().mockResolvedValue(target),
    maintainFileGrant: vi.fn().mockReturnValue(vi.fn()),
  } as unknown as ApplicationEventManager
  render(
    <TempAttachmentContext.Provider value={{
      chatSpaceId: 'space-1',
      events,
      archive: vi.fn(),
      readArchive: vi.fn(overrides.readArchive ?? (() => Promise.resolve(null))),
    }}>
      <ArchivedSpaceContext.Provider value={overrides.archived ?? false}>
        <TempAttachmentChip name="draft.txt" receiptId={RECEIPT_ID} />
      </ArchivedSpaceContext.Provider>
    </TempAttachmentContext.Provider>,
  )
}

describe('TempAttachmentChip', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('isolates pending downloads when access changes for the same receipt', async () => {
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    let resolveOld!: (blob: Blob) => void
    let resolveCurrent!: (blob: Blob) => void
    const old = new Promise<Blob>(resolve => { resolveOld = resolve })
    const current = new Promise<Blob>(resolve => { resolveCurrent = resolve })
    const readArchive = vi.fn<(_id: string, signal: AbortSignal) => Promise<Blob>>()
      .mockReturnValueOnce(old).mockReturnValueOnce(current)
    const chip = () => <TempAttachmentContext.Provider value={{ chatSpaceId: '1', events: {} as ApplicationEventManager, archive: vi.fn(), readArchive }}>
      <TempAttachmentChip name="draft.txt" receiptId={RECEIPT_ID} />
    </TempAttachmentContext.Provider>
    const { rerender } = render(chip())
    const download = screen.getByRole('button', { name: '下载 draft.txt' })
    fireEvent.click(download)
    rerender(chip())
    expect(readArchive.mock.calls[0][1].aborted).toBe(true)
    expect(download).toBeEnabled()
    fireEvent.click(download)
    expect(readArchive).toHaveBeenCalledTimes(2)
    await act(async () => resolveOld(new Blob(['old'])))
    expect(click).not.toHaveBeenCalled()
    expect(download).toBeDisabled()
    rerender(chip())
    expect(readArchive.mock.calls[1][1].aborted).toBe(true)
    await act(async () => resolveCurrent(new Blob(['current'])))
    expect(click).not.toHaveBeenCalled()
  })

  it.each([true, false])('allows download but not save in archived spaces (saved: %s)', async saved => {
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockResolvedValue('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    renderChip({ archived: true, readArchive: async () => saved ? new Blob(['content']) : null })
    expect(screen.getAllByRole('button')).toHaveLength(1)
    fireEvent.click(screen.getByRole('button', { name: '下载 draft.txt' }))
    await waitFor(() => expect(click).toHaveBeenCalledOnce())
    expect(read).toHaveBeenCalledTimes(saved ? 0 : 1)
  })

  it('downloads through the relay without secure-context randomUUID', async () => {
    vi.stubGlobal('crypto', { getRandomValues: crypto.getRandomValues.bind(crypto) })
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockResolvedValue('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    renderChip()
    fireEvent.click(screen.getByRole('button', { name: '下载 draft.txt' }))
    await waitFor(() => expect(click).toHaveBeenCalledOnce())
    expect(read).toHaveBeenCalledOnce()
  })

  it('shows a failure for digest mismatch and allows retrying the download', async () => {
    const read = vi.spyOn(tempFileApi, 'readTempFile')
      .mockRejectedValueOnce(new TempFileError('DIGEST_MISMATCH'))
      .mockResolvedValueOnce('Relay')
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    renderChip()
    const download = screen.getByRole('button', { name: '下载 draft.txt' })
    fireEvent.click(download)

    expect(await screen.findByText('资源不可用')).toBeInTheDocument()
    expect(download).not.toBeDisabled()

    fireEvent.click(download)
    await waitFor(() => expect(read).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(screen.queryByText('资源不可用')).not.toBeInTheDocument())
    expect(download).not.toBeDisabled()
    expect(click).toHaveBeenCalledTimes(1)
  })

  it('shows offline hint without disabling the download button', async () => {
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockRejectedValue(new TempFileError('OFFLINE'))

    renderChip()
    const download = screen.getByRole('button', { name: '下载 draft.txt' })
    fireEvent.click(download)

    expect(await screen.findByText('离线')).toBeInTheDocument()
    expect(screen.queryByText('资源不可用')).not.toBeInTheDocument()
    expect(download).not.toBeDisabled()
    expect(read).toHaveBeenCalledTimes(1)
  })
})
