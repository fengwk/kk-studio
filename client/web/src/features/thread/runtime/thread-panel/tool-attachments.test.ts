import { describe, expect, it } from 'vitest'
import {
  formatToolAttachmentFallback,
  getToolAttachmentLabel,
  getToolAttachmentUrls,
} from '@/features/thread/runtime/thread-panel/tool-attachments'

const image = { type: 'image' as const, name: 'cover.png', mime: 'image/png' }

describe('tool-attachments', () => {
  it('uses the data URI MIME (case-insensitive and separate from its parameters)', () => {
    const data = 'DATA:IMAGE/PNG;base64,aW1n'
    expect(getToolAttachmentUrls({ ...image, data: ` ${data} ` }))
      .toEqual({ src: data, href: data, inline: true })
  })

  it.each([
    ['file', 'data:image/png;base64,aW1n'],
    ['image', 'data:audio/wav;base64,UklGRg=='],
    ['image', 'data:image/tiff;base64,SUkqAA=='],
    ['audio', 'data:audio/unknown;base64,aW1n'],
    ['file', 'data:;charset=utf-8,hello'],
  ] as const)('keeps %s %s download-only when it cannot be previewed', (type, data) => {
    expect(getToolAttachmentUrls({ ...image, type, data }))
      .toEqual({ src: null, href: data, inline: true })
  })

  it.each([
    'data:Image/SVG+XML,diagram',
    'data:text/html;charset=utf-8,document',
    'data:application/xhtml+xml,document',
    'data:image/png;base64',
  ])('does not embed or link active or malformed inline data (%s)', (data) => {
    expect(getToolAttachmentUrls({ ...image, data }))
      .toEqual({ src: null, href: null, inline: true })
  })

  it.each(['https://example.test/image.png', 'http://example.test/image.png'])(
    'links %s without automatically requesting it',
    (data) => {
      expect(getToolAttachmentUrls({ ...image, data }))
        .toEqual({ src: null, href: data, inline: false })
    },
  )

  it.each(['file:///tmp/a', 's3://b/a', 'javascript:alert(1)', 'ftp://x/y', ''])(
    'does not create a URL for %s',
    (data) => {
      expect(getToolAttachmentUrls({ ...image, data }))
        .toEqual({ src: null, href: null, inline: false })
    },
  )

  it('exposes consistent labels and fallbacks', () => {
    const attachment = {
      type: 'audio' as const,
      name: '',
      mime: 'audio/mpeg',
      data: '',
    }

    expect(getToolAttachmentLabel(attachment)).toBe('audio/mpeg')
    expect(formatToolAttachmentFallback(attachment)).toBe('[audio] audio/mpeg')
    expect(getToolAttachmentLabel({ ...attachment, mime: '' })).toBe('audio 附件')
    expect(formatToolAttachmentFallback({ ...attachment, mime: '', name: 'preview.mp3' })).toBe('[audio] preview.mp3')
  })
})
