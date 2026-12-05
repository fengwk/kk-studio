import { createContext, useContext, useEffect, useRef, useState } from 'react'
import { readTempFile, TempFileError } from '@/platform/mux/tempFile'
import type { ApplicationEventManager } from '@/shared/app-events/manager'
import { useI18n } from '@/shared/i18n'

// eslint-disable-next-line react-refresh/only-export-components
export const TempAttachmentContext = createContext<{ chatSpaceId: string; events: ApplicationEventManager } | null>(null)

export function TempAttachmentChip({ name, receiptId }: { name: string; receiptId: string }) {
  const { t } = useI18n()
  const access = useContext(TempAttachmentContext)
  const [status, setStatus] = useState('')
  const request = useRef<AbortController>(null)
  useEffect(() => () => request.current?.abort(), [receiptId, access])

  async function download() {
    if (!access || status === 'READING') return
    const controller = new AbortController()
    request.current = controller
    setStatus('READING')
    try {
      const session = await access.events.openRelay({ mode: 'read', chatSpaceId: access.chatSpaceId, receiptId })
      const close = () => session.close()
      controller.signal.addEventListener('abort', close, { once: true })
      try {
        controller.signal.throwIfAborted()
        const chunks: Uint8Array<ArrayBuffer>[] = []
        await readTempFile(session, bytes => { chunks.push(new Uint8Array(bytes)) })
        controller.signal.throwIfAborted()
        const url = URL.createObjectURL(new Blob(chunks, { type: 'application/octet-stream' }))
        const link = document.createElement('a')
        link.href = url
        link.download = name
        link.click()
        window.setTimeout(() => URL.revokeObjectURL(url), 0)
        setStatus('')
      } finally {
        controller.signal.removeEventListener('abort', close)
        session.close()
      }
    } catch (error) {
      if (!controller.signal.aborted) setStatus(error instanceof TempFileError ? error.status : 'FAILED')
    }
  }

  const unavailable = !access || ['EXPIRED', 'REMOVED', 'UNAVAILABLE', 'DENIED'].includes(status)
  return <span className="resource-attachment-link is-file">
    <button type="button" className="resource-attachment-download" aria-label={t('ai.runtime.message.downloadResource', { name })}
      disabled={unavailable || status === 'READING'} onClick={() => void download()}>{name}</button>
    {unavailable ? <span role="status">{t('ai.runtime.message.resourceUnavailable')}</span> : status === 'OFFLINE'
      ? <span role="status">{t('workspace.offline')}</span> : status === 'FAILED'
        ? <span role="status">{t('ai.runtime.message.resourceUnavailable')}</span> : null}
  </span>
}
