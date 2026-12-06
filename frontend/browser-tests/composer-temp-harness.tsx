import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { setLocale } from '@/shared/i18n'
import { TempFileError } from '@/platform/mux/tempFile'
import type { TempAttachmentUpload } from '@/platform/mux/temp-attachments'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import { ThreadComposer } from '@/features/thread/runtime/thread-panel/ThreadComposer'

setLocale('en-US')

declare global {
  interface Window {
    completeProgressTempUpload: (() => void) | null
  }
}

window.completeProgressTempUpload = null

const tempUpload: TempAttachmentUpload = async (_operationId, file, onProgress) => {
  if (file.name === 'progress.txt') {
    onProgress(0.42)
    await new Promise<void>((resolve) => {
      window.completeProgressTempUpload = resolve
    })
    return '00000000-0000-0000-0000-000000000001'
  }
  if (file.name === 'offline.txt') {
    throw new TempFileError('OFFLINE')
  }
  if (file.name === 'expired.txt') {
    throw new TempFileError('EXPIRED')
  }
  if (file.name === 'preview.svg') {
    return '00000000-0000-0000-0000-000000000002'
  }
  throw new Error(`Unexpected test file: ${file.name}`)
}

export function ComposerTempHarness() {
  const [parts, setParts] = useState<ComposerPart[]>([])

  return (
    <div style={{ height: '100vh', display: 'flex', flexDirection: 'column', padding: 16 }}>
      <div style={{ flex: 1 }} />
      <ThreadComposer
        parts={parts}
        pending={false}
        disabled={false}
        onPartsChange={setParts}
        onSubmit={() => undefined}
        onCommand={() => undefined}
        tempUpload={tempUpload}
      />
    </div>
  )
}

const rootElement = document.getElementById('root')
if (rootElement) {
  createRoot(rootElement).render(<ComposerTempHarness />)
}
