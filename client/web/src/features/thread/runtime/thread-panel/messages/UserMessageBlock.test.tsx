import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline-builder'
import { UserMessageBlock } from '@/features/thread/runtime/thread-panel/messages/UserMessageBlock'
import { ResourceBlobUrlContext } from '@/features/thread/runtime/thread-panel/messages/ResourceBlobUrlContext'

import { TempAttachmentContext } from './TempAttachmentChip'
import type { ApplicationEventManager } from '@/platform/app-events/manager'
import { TempFileError } from '@/platform/mux/tempFile'
import * as tempFileApi from '@/platform/mux/tempFile'
import { daemonConnections, RegrantRequiredError } from '@/platform/mux/daemon-connections'
import type { MuxStream } from '@/platform/mux/session'

const text = (value: string) => ({ type: 'text' as const, text: value })
const image = (name: string) => ({ type: 'resource' as const, fileToken: '00000000-0000-0000-0000-000000000001', name, mediaType: 'image/png' })

function message(contents: Record<string, unknown>[]) {
  const timeline = buildThreadTimeline([{
    entryId: 'user-1',
    sessionId: 'session-1',
    parentEntryId: null,
    entryType: 'MESSAGE',
    payload: { message: { role: 'USER', contents } },
    createdAt: 1790380800,
    usageCost: null,
  }], [], [])
  const projected = timeline.messages[0]!
  if (projected.role !== 'user') {
    throw new Error('Expected a user message')
  }
  return projected
}

describe('UserMessageBlock ordered contents', () => {
  it('offers actions for a shared file in plain user text without the source session', () => {
    const token = '12345678-1234-1234-1234-123456789abc'
    const { container } = render(<UserMessageBlock message={message([text(`查看 resource://files/${token}。`)])} />)
    expect(screen.getByRole('button', { name: '预览' })).toBeEnabled()
    expect(screen.getByRole('button', { name: '下载' })).toBeEnabled()
    expect(container).not.toHaveTextContent(token)
    expect(container).toHaveTextContent('。')
  })

  // 从持久消息投影到实际 DOM，确保不是只在组件 mock 中保留顺序。
  it.each([
    [text('这是啥'), image('a.png'), text('老鼠么')],
    [image('a.png'), text('中间'), image('b.png')],
    [text('前'), image('a.png'), image('a.png'), text('后')],
    [image('a.png')],
    [text('第一行\n第二行'), text('另一段')],
  ])('preserves content order for %j', async (...contents) => {
    const projected = message(contents)
    const { container, unmount } = render(
      <ResourceBlobUrlContext.Provider value={async (fileToken) => ({
        original: `https://media.test/${fileToken}`,
        preview: `https://media.test/preview/${fileToken}`,
        mediaType: 'image/png',
      })}>
        <UserMessageBlock message={projected} />
      </ResourceBlobUrlContext.Provider>,
    )
    const imageCount = contents.filter((content) => content.type === 'resource').length
    if (imageCount > 0) {
      expect(await screen.findAllByRole('img')).toHaveLength(imageCount)
    }
    const section = container.querySelector('.thread-block-user')!
    const actual = [...section.children].map((child) => {
      const img = child.querySelector('img')
      return img ? { type: 'resource', name: img.alt } : { type: 'text', text: child.textContent }
    })
    expect(actual).toEqual(contents.map((content) =>
      content.type === 'resource'
        ? { type: 'resource', name: content.name }
        : { type: 'text', text: content.text },
    ))
    // 图片依然使用缩略图，点击打开原图，不因顺序修复改变资源解析行为。
    if (imageCount > 0) {
      const preview = screen.getAllByRole('img')[0]!
      expect(preview.getAttribute('src')).toContain('/preview/')
      fireEvent.click(preview.closest('button')!)
      const dialog = screen.getByRole('dialog')
      expect(within(dialog).getByRole('img').getAttribute('src')).not.toContain('/preview/')
    }
    unmount()
  })

  it('shows the accepted image and the server omission note from history', async () => {
    const note = 'Image limit: kept the first 1 images and omitted 1 additional image(s) from this message before saving it to history.'
    const projected = message([{ ...image('kept.png'), imageTier: '720P' }, text(note)])
    // 召回到 Composer 时仍可用冻结的档位，不按文件名猜测图片。
    expect(projected.contents?.[0]).toMatchObject({ type: 'resource', imageTier: '720P' })
    render(
      <ResourceBlobUrlContext.Provider value={async () => ({
        original: 'https://media.test/kept.png', preview: null, mediaType: 'image/png',
      })}>
        <UserMessageBlock message={projected} />
      </ResourceBlobUrlContext.Provider>,
    )
    expect(await screen.findByRole('img', { name: 'kept.png' })).toBeInTheDocument()
    expect(screen.getByText(note)).toBeInTheDocument()
  })

  // 资源无法解析时，错误占位也必须保留在原位置。
  it('keeps an unavailable resource between text blocks', async () => {
    const { container } = render(
      <UserMessageBlock message={message([text('前'), image('gone.png'), text('后')])} />,
    )
    await screen.findByText('资源不可用')
    const blocks = container.querySelector('.thread-block-user')!.children
    expect(blocks[0]).toHaveTextContent('前')
    expect(blocks[1]).toHaveTextContent('[gone.png]')
    expect(blocks[2]).toHaveTextContent('后')
  })

  it('reads the historical attachment by receipt and marks expired bytes unavailable', async () => {
    const receiptId = '2004449425989131639'
    const requestFileGrant = vi.fn().mockRejectedValue(new TempFileError('EXPIRED'))
    const events = { requestFileGrant, maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive: async () => null }}>
      <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'draft.png', relativePath: '.kk-studio/temp/a/draft.png' }])} />
    </TempAttachmentContext.Provider>)
    const download = screen.getByRole('button', { name: /draft\.png/ })
    fireEvent.click(download)
    await waitFor(() => expect(requestFileGrant).toHaveBeenCalledWith(expect.objectContaining({
      mode: 'read', receiptId, chatSpaceId: 'space', operationId: expect.any(String),
    }), expect.any(AbortSignal)))
    expect(await screen.findByText('资源不可用')).toBeInTheDocument()
    expect(download).toBeDisabled()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  it('re-grants once when reading a receipt needs a new Daemon connection', async () => {
    const receiptId = '2004449425989131639'
    const target = {
      environmentId: '286349917998447377',
      daemonInstanceId: '22222222-2222-4222-8222-222222222222', daemonPublicKey: 'A'.repeat(43), p2p: null,
    }
    const requestFileGrant = vi.fn().mockResolvedValue(target)
    const stop = vi.fn()
    const events = {
      requestFileGrant, maintainFileGrant: vi.fn().mockResolvedValue(stop),
    } as unknown as ApplicationEventManager
    const openStream = vi.spyOn(daemonConnections, 'openStream')
      .mockRejectedValueOnce(new RegrantRequiredError('Daemon instance changed'))
      .mockResolvedValueOnce({ stream: {} as MuxStream, route: 'Relay' })
    const operationIds: string[] = []
    const read = vi.spyOn(tempFileApi, 'readTempFile').mockImplementation(async (connection, operationId, _write, signal) => {
      operationIds.push(operationId)
      await connection.openStream('file', new Uint8Array(), 2, signal)
      return 'Relay'
    })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    try {
      render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive: async () => null }}>
        <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'draft.txt', relativePath: '.kk-studio/temp/a/draft.txt' }])} />
      </TempAttachmentContext.Provider>)
      fireEvent.click(screen.getByRole('button', { name: /draft\.txt/ }))
      await waitFor(() => expect(click).toHaveBeenCalledOnce())
      expect(requestFileGrant).toHaveBeenCalledTimes(2)
      const firstIntent = requestFileGrant.mock.calls[0]![0]
      expect(requestFileGrant.mock.calls[1]![0]).toEqual(firstIntent)
      expect(firstIntent).toMatchObject({ mode: 'read', receiptId, operationId: expect.any(String) })
      expect(operationIds).toEqual([firstIntent.operationId, firstIntent.operationId])
      expect(openStream).toHaveBeenCalledTimes(2)
      expect(stop).toHaveBeenCalledTimes(2)
    } finally {
      click.mockRestore()
      read.mockRestore()
      openStream.mockRestore()
    }
  })

  it('downloads archived history through the Session and never opens a host relay', async () => {
    const receiptId = '2004449425989131639'
    const requestFileGrant = vi.fn()
    const events = { requestFileGrant, maintainFileGrant: vi.fn() } as unknown as ApplicationEventManager
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const readArchive = vi.fn().mockResolvedValue(new Blob(['saved']))
    try {
      render(<TempAttachmentContext.Provider value={{ chatSpaceId: 'space', events, archive: vi.fn(), readArchive }}>
        <UserMessageBlock message={message([{ type: 'temp_file', receiptId, name: 'saved.txt', relativePath: '.kk-studio/temp/a/saved.txt' }])} />
      </TempAttachmentContext.Provider>)
      fireEvent.click(screen.getByRole('button', { name: /saved\.txt/ }))
      await waitFor(() => expect(click).toHaveBeenCalledOnce())
      expect(readArchive).toHaveBeenCalledWith(receiptId, expect.any(AbortSignal))
      expect(requestFileGrant).not.toHaveBeenCalled()
    } finally {
      click.mockRestore()
    }
  })

  // 无资源的纯文本展示模型无需构造内容数组，空文本不制造空块。
  it('renders plain text and omits empty text blocks', () => {
    const base = message([text('纯文本')])
    const { container, rerender } = render(<UserMessageBlock message={{ ...base, contents: undefined }} />)
    expect(screen.getByText('纯文本')).toBeInTheDocument()
    rerender(<UserMessageBlock message={{ ...base, contents: [text('')] }} />)
    expect(container.querySelector('.thread-block-user')).toBeEmptyDOMElement()
  })
})
