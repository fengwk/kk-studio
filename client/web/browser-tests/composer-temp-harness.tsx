import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { setLocale } from '@/shared/i18n'
import { TempFileError } from '@/platform/mux/tempFile'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import { ThreadComposer } from '@/features/thread/runtime/thread-panel/ThreadComposer'

setLocale('en-US')

interface UploadCallRecord {
  operationId: string
  filename: string
  reconcile: boolean
  aborted: boolean
}

declare global {
  interface Window {
    completeProgressTempUpload: (() => void) | null
    tempUploadCalls: UploadCallRecord[]
  }
}

window.completeProgressTempUpload = null
window.tempUploadCalls = []

const tempUpload: TempAttachmentUpload = async (operationId, file, onProgress, signal, reconcile, onRoute) => {
  const entry: UploadCallRecord = {
    operationId,
    filename: file.name,
    reconcile,
    aborted: signal.aborted,
  }
  window.tempUploadCalls.push(entry)
  signal.addEventListener('abort', () => {
    entry.aborted = true
  }, { once: true })

  if (file.name === 'progress.txt') {
    onProgress(0.42)
    onRoute?.('P2P')
    await new Promise<void>((resolve) => {
      window.completeProgressTempUpload = resolve
    })
    return { receiptId: '00000000-0000-0000-0000-000000000001', route: 'P2P' }
  }
  if (file.name === 'offline.txt') {
    if (reconcile) {
      onRoute?.('Relay')
      onProgress(1)
      return { receiptId: '00000000-0000-0000-0000-000000000003', route: 'Relay' }
    }
    throw new TempFileError('OFFLINE')
  }
  if (file.name === 'expired.txt') {
    throw new TempFileError('EXPIRED')
  }
  if (file.name === 'preview.svg') {
    onRoute?.('Relay')
    return { receiptId: '00000000-0000-0000-0000-000000000002', route: 'Relay' }
  }
  throw new Error(`Unexpected test file: ${file.name}`)
}

export function ComposerTempHarness() {
  const [scope, setScope] = useState<'session-a' | 'session-b'>('session-a')
  const [drafts, setDrafts] = useState<Record<'session-a' | 'session-b', ComposerPart[]>>({
    'session-a': [],
    'session-b': [],
  })
  const [placementAvailable, setPlacementAvailable] = useState(true)
  const parts = drafts[scope]

  const setParts = (next: ComposerPart[]) => {
    setDrafts((current) => ({ ...current, [scope]: next }))
  }

  return (
    <div style={{ height: '100vh', display: 'flex', flexDirection: 'column', gap: 12, padding: 16 }}>
      <div style={{ display: 'flex', gap: 12, alignItems: 'center' }}>
        <button
          id="switch-session-btn"
          type="button"
          onClick={() => setScope((current) => (current === 'session-a' ? 'session-b' : 'session-a'))}
        >
          Switch session ({scope})
        </button>
        <label>
          <input
            id="placement-toggle"
            type="checkbox"
            checked={placementAvailable}
            onChange={(event) => setPlacementAvailable(event.currentTarget.checked)}
          />
          Placement available
        </label>
      </div>
      <div style={{ flex: 1 }} />
      <ThreadComposer
        parts={parts}
        pending={false}
        disabled={false}
        scope={scope}
        onPartsChange={setParts}
        onSubmit={() => undefined}
        onCommand={() => undefined}
        tempUpload={placementAvailable ? tempUpload : null}
      />
    </div>
  )
}

const rootElement = document.getElementById('root')
if (rootElement) {
  createRoot(rootElement).render(<ComposerTempHarness />)
}
