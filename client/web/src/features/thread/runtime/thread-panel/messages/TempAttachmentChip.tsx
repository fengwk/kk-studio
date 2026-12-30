import { createContext, useContext, useLayoutEffect, useRef, useState } from 'react'
import { readTempFile, TempFileError, type TempFileRoute } from '@/platform/mux/tempFile'
import { daemonConnections, RegrantRequiredError } from '@/platform/mux/daemon-connections'
import { FileGrantError, type ApplicationEventManager } from '@/platform/app-events/manager'
import { useI18n } from '@/shared/i18n'
import { createUuid } from '@/shared/lib/uuid'
import { ArchivedSpaceContext } from '../../archived-space-context'
import './resource-attachments.css'

// eslint-disable-next-line react-refresh/only-export-components
export const TempAttachmentContext = createContext<{
  chatSpaceId: string
  events: ApplicationEventManager
  archive: (receiptId: string, signal: AbortSignal) => Promise<void>
  readArchive: (receiptId: string, signal: AbortSignal) => Promise<Blob | null>
} | null>(null)

type TempAttachmentStatus = 'idle' | 'busy' | 'offline' | 'unavailable' | 'failed'

function failureStatus(error: unknown): TempAttachmentStatus {
  const reason = error instanceof TempFileError || error instanceof FileGrantError ? error.status : 'FAILED'
  if (reason === 'OFFLINE') return 'offline'
  if (reason === 'EXPIRED' || reason === 'REMOVED' || reason === 'UNAVAILABLE' || reason === 'DENIED') {
    return 'unavailable'
  }
  return 'failed'
}

export function TempAttachmentChip({ name, receiptId }: { name: string; receiptId: string }) {
  const { t } = useI18n()
  const access = useContext(TempAttachmentContext)
  const archived = useContext(ArchivedSpaceContext)
  const [status, setStatus] = useState<TempAttachmentStatus>('idle')
  const [saved, setSaved] = useState(false)
  const [route, setRoute] = useState<TempFileRoute | null>(null)
  const active = useRef<AbortController>(null)
  useLayoutEffect(() => () => {
    active.current?.abort()
    active.current = null
    setStatus('idle')
    setSaved(false)
    setRoute(null)
  }, [receiptId, access])

  async function run(action: 'download' | 'save') {
    if (!access || active.current || (action === 'save' && archived)) return
    const controller = new AbortController()
    active.current = controller
    setStatus('busy')
    setRoute(null)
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
          const operationId = createUuid()
          const intent = { mode: 'read' as const, chatSpaceId, receiptId, operationId }
          for (let attempt = 0; ; attempt++) {
            signal.throwIfAborted()
            const target = await events.requestFileGrant(intent, signal)
            signal.throwIfAborted()
            const stopMaintaining = await events.maintainFileGrant(intent, signal)
            const connection = {
              openStream: (type: 'file', params: Uint8Array, priority: number, streamSignal?: AbortSignal) =>
                daemonConnections.openStream(target, type, params, priority, streamSignal, events),
            }
            try {
              signal.throwIfAborted()
              const chunks: Uint8Array<ArrayBuffer>[] = []
              const route = await readTempFile(connection, operationId, bytes => { chunks.push(new Uint8Array(bytes)) }, signal, route => { if (!signal.aborted) setRoute(route) })
              signal.throwIfAborted()
              setRoute(route)
              saveDownload(new Blob(chunks, { type: 'application/octet-stream' }), name)
              break
            } catch (error) {
              if (attempt !== 0 || !(error instanceof RegrantRequiredError)) throw error
              signal.throwIfAborted()
              setRoute(null)
            } finally {
              stopMaintaining()
            }
          }
        }
      }
      setStatus('idle')
    } catch (error) {
      if (!signal.aborted) setStatus(failureStatus(error))
    } finally {
      if (active.current === controller) active.current = null
    }
  }

  const unavailable = !access || status === 'unavailable'
  const busy = status === 'busy'
  return <span className="resource-attachment-link is-file">
    <button type="button" className="resource-attachment-download" aria-label={t('ai.runtime.message.downloadResource', { name })}
      disabled={unavailable || busy} onClick={() => void run('download')}>{name}</button>
    {saved ? <span role="status">{t('ai.runtime.message.resourceSaved')}</span> : access && !archived && !unavailable &&
      <button type="button" className="resource-attachment-download" disabled={busy}
        onClick={() => void run('save')}>{t('ai.runtime.message.saveResource')}</button>}
    {route && <span role="status">{t('ai.runtime.composer.transferRoute', {
      route: t(route === 'P2P' ? 'ai.runtime.composer.transferRouteP2P' : 'ai.runtime.composer.transferRouteRelay'),
    })}</span>}
    {status === 'offline' ? <span role="status">{t('chatSpace.offline')}</span>
      : unavailable || status === 'failed' ? <span role="status">{t('ai.runtime.message.resourceUnavailable')}</span> : null}
  </span>
}

function saveDownload(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = name
  try {
    link.click()
  } finally {
    window.setTimeout(() => URL.revokeObjectURL(url), 0)
  }
}
