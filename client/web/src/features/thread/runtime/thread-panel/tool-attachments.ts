import type { ToolAttachment } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { translate } from '@/shared/i18n'

export function getToolAttachmentLabel(attachment: ToolAttachment): string {
  return (
    attachment.name
    || attachment.mime
    || translate('ai.runtime.message.attachment', { type: attachment.type })
  )
}

const INLINE_RASTER_TYPES = new Set([
  'image/apng', 'image/avif', 'image/bmp', 'image/gif', 'image/jpeg', 'image/png',
  'image/webp', 'image/x-icon', 'image/vnd.microsoft.icon',
])

/** 仅同类的内联媒体可自动预览；远程资源只提供显式链接。 */
export function getToolAttachmentUrls(attachment: ToolAttachment): {
  src: string | null
  href: string | null
  inline: boolean
} {
  const uri = attachment.data.trim()
  if (!/^data:/i.test(uri)) {
    return { src: null, href: /^https?:\/\//i.test(uri) ? uri : null, inline: false }
  }

  const comma = uri.indexOf(',')
  if (comma === -1) {
    return { src: null, href: null, inline: true }
  }
  // 只解析实际 URI 的 MIME，不看附件声明或文件名，也不扫描正文。
  const mediaType = uri.slice(5, comma).replace(/[\t\n\r]/g, '').trim().replace(/;base64$/i, '')
  const mime = mediaType.split(';', 1)[0]!.trim().toLowerCase()
  const active = mime === 'text/html' || mime === 'image/svg+xml' || mime === 'application/xhtml+xml'
  const { type } = attachment
  const previewable = type === 'image'
    ? INLINE_RASTER_TYPES.has(mime)
    : (type === 'audio' || type === 'video') && mime.startsWith(`${type}/`)
      && Boolean(document.createElement(type).canPlayType(mediaType))
  return {
    src: previewable ? uri : null,
    href: active ? null : uri,
    inline: true,
  }
}

export function formatToolAttachmentFallback(attachment: ToolAttachment): string {
  const suffix = attachment.name || attachment.mime || translate('ai.runtime.message.binaryPayload')
  return `[${attachment.type}] ${suffix}`
}
