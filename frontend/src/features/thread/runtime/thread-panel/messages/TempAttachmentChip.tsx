import { createContext, useContext, useEffect, useRef, useState } from 'react'
import { readTempFile, TempFileError } from '@/platform/mux/tempFile'
import type { ApplicationEventManager } from '@/shared/app-events/manager'
import { useI18n } from '@/shared/i18n'

// eslint-disable-next-line react-refresh/only-export-components
export const TempAttachmentContext = createContext<{
  chatSpaceId: string
  events: ApplicationEventManager
  archive: (receiptId: string, signal: AbortSignal) => Promise<void>
  readArchive: (receiptId: string, signal: AbortSignal) => Promise<Blob | null>
} | null>(null)

export function TempAttachmentChip({ name, receiptId }: { name: string; receiptId: string }) {
  const { t } = useI18n()
  const access = useContext(TempAttachmentContext)
  const [status, setStatus] = useState('')
  const [saved, setSaved] = useState(false)
  const active = useRef<AbortController>(null)
  useEffect(() => () => active.current?.abort(), [receiptId, access])

  async function run(action: 'download' | 'save') {
    if (!access || active.current) return
    const controller = new AbortController()
    active.current = controller
    setStatus('BUSY')
    const { signal } = controller
    const { chatSpaceId, events } = access
    try {
      if (action === 'save') {
        await access.archive(receiptId, signal)
        signal.throwIfAborted()
        setSaved(true)
      } else {
        const blob = await access.readArchive(receiptId, signal)
        signal.throwIfAborted()
        if (blob) {
          setSaved(true)
          saveDownload(blob, name)
        } else {
          const session = await events.openRelay({ mode: 'read', chatSpaceId, receiptId })
          const close = () => session.close()
          signal.addEventListener('abort', close, { once: true })
          try {
            signal.throwIfAborted()
            const chunks: Uint8Array<ArrayBuffer>[] = []
            await readTempFile(session, bytes => { chunks.push(new Uint8Array(bytes)) })
            signal.throwIfAborted()
            saveDownload(new Blob(chunks, { type: 'application/octet-stream' }), name)
          } finally {
            signal.removeEventListener('abort', close)
            session.close()
          }
        }
      }
      setStatus('')
    } catch (error) {
      if (!signal.aborted) setStatus(error instanceof TempFileError ? error.status : 'FAILED')
    } finally {
      active.current = null
    }
  }

  const unavailable = !access || ['EXPIRED', 'REMOVED', 'UNAVAILABLE', 'DENIED'].includes(status)
  return <span className="resource-attachment-link is-file">
    <button type="button" className="resource-attachment-download" aria-label={t('ai.runtime.message.downloadResource', { name })}
      disabled={unavailable || status === 'BUSY'} onClick={() => void run('download')}>{name}</button>
    {saved ? <span role="status">{t('ai.runtime.message.resourceSaved')}</span> : access && !unavailable &&
      <button type="button" className="resource-attachment-download" disabled={status === 'BUSY'}
        onClick={() => void run('save')}>{t('ai.runtime.message.saveResource')}</button>}
    {unavailable || status === 'FAILED' ? <span role="status">{t('ai.runtime.message.resourceUnavailable')}</span> : status === 'OFFLINE'
      ? <span role="status">{t('workspace.offline')}</span> : null}
  </span>
}

function saveDownload(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = name
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 0)
}
