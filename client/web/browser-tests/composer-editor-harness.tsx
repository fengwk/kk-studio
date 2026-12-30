import { useCallback, useMemo, useState } from 'react'
import { createRoot } from 'react-dom/client'
import '@/styles.css'
import { setLocale, type AppLocale } from '@/shared/i18n'
import { ThreadComposer } from '@/features/thread/runtime/thread-panel/ThreadComposer'
import { THREAD_COMMANDS } from '@/features/thread/runtime/thread-panel/thread-commands'
import type { ComposerPart } from '@/features/thread/composer'
import type { TempAttachmentUpload } from '@/platform/app-events/temp-attachments'
import { TempFileError } from '@/platform/mux/tempFile'

const harnessParams = new URLSearchParams(window.location.search)
const harnessLocale: AppLocale = harnessParams.get('locale') === 'en-US' ? 'en-US' : 'zh-CN'
setLocale(harnessLocale)

declare global {
  interface Window {
    imageUploadTestResult: {
      uploaded: File | null
    }
  }
}
window.imageUploadTestResult = { uploaded: null }

/** 可控失败开关：下一次上传在显式释放后失败，便于在异步失败前发起 IME 组合。 */
let failNextUpload = false
let uploadCounter = 0

function createFakeTempUpload(): TempAttachmentUpload {
  return async (_operationId, file, onProgress, _signal, _reconcile, onRoute) => {
    window.imageUploadTestResult.uploaded = file
    uploadCounter += 1
    onRoute?.('P2P')
    onProgress(0.3)
    if (failNextUpload) {
      failNextUpload = false
      await new Promise<void>((resolve) => {
        window.addEventListener('release-upload-failure', () => resolve(), { once: true })
      })
      throw new TempFileError('OFFLINE')
    }
    onProgress(1)
    return { receiptId: String(uploadCounter), route: 'P2P' }
  }
}

export function ComposerEditorHarness() {
  const [parts, setParts] = useState<ComposerPart[]>([])
  const [submitCount, setSubmitCount] = useState(0)
  const [lastSubmitted, setLastSubmitted] = useState<string | null>(null)
  const [lastCommand, setLastCommand] = useState<string | null>(null)
  const [active, setActive] = useState(true)
  const [disabled, setDisabled] = useState(false)
  const tempUpload = useMemo(() => createFakeTempUpload(), [])

  const handleSubmit = useCallback((_payload: ComposerPart[], localDraft: ComposerPart[]) => {
    setSubmitCount((count) => count + 1)
    setLastSubmitted(JSON.stringify(localDraft))
    setParts([])
  }, [])

  return (
    <div
      data-testid="harness-scroll"
      style={{
        boxSizing: 'border-box',
        height: '100%',
        overflowY: 'auto',
        display: 'flex',
        flexDirection: 'column',
        gap: 12,
        padding: 16,
      }}
    >
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, alignItems: 'center' }}>
        <button id="outside-btn" type="button">
          外部按钮
        </button>
        <button
          id="fail-upload-btn"
          type="button"
          onClick={() => {
            failNextUpload = true
          }}
        >
          使下一次上传失败
        </button>
        <label>
          <input
            id="active-toggle"
            type="checkbox"
            checked={active}
            onChange={(event) => setActive(event.currentTarget.checked)}
          />
          根 Composer 可见
        </label>
        <label>
          <input
            id="disabled-toggle"
            type="checkbox"
            checked={disabled}
            onChange={(event) => setDisabled(event.currentTarget.checked)}
          />
          草稿只读
        </label>
      </div>
      <pre id="parts-json" style={{ margin: 0 }}>
        {JSON.stringify(parts)}
      </pre>
      <div>
        提交次数：<span id="submit-count">{submitCount}</span>
      </div>
      <div>
        最近提交：<span id="last-submitted">{lastSubmitted ?? 'none'}</span>
      </div>
      <div>
        最近命令：<span id="last-command-val">{lastCommand ?? 'none'}</span>
      </div>
      <div style={{ flex: 1 }} />
      <div id="root-pane" data-testid="root-pane">
        <ThreadComposer
          parts={parts}
          pending={false}
          disabled={disabled}
          focusOnEscape
          active={active}
          onPartsChange={setParts}
          onSubmit={handleSubmit}
          onCommand={(command) => setLastCommand(command.id)}
          commands={THREAD_COMMANDS}
          tempUpload={tempUpload}
        />
      </div>
    </div>
  )
}

const rootElement = document.getElementById('root')
if (rootElement) {
  createRoot(rootElement).render(<ComposerEditorHarness />)
}
