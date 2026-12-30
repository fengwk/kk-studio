import { useState } from 'react'
import { request } from '@/shared/api/client'
import type { IdeRecoveryEntryDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Dialog } from '@/shared/ui/overlays/Dialog'

interface BufferCopy { path: string; text: string; edited: boolean }

function download(copy: BufferCopy) {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([copy.text], { type: 'text/plain;charset=utf-8' }))
  link.download = 'recovered.txt'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}

export function IdeRecovery({ environmentId, spaceId, ready }: { environmentId: string; spaceId: string; ready: boolean }) {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  const [entries, setEntries] = useState<IdeRecoveryEntryDTO[]>([])
  const [cursor, setCursor] = useState('')
  const [confirm, setConfirm] = useState('')
  const [copy, setCopy] = useState<BufferCopy>()

  function send(entry?: IdeRecoveryEntryDTO, document = 0, offset = 0, remove = false) {
    return request('POST /api/ide/environments/{environmentId}/recovery', {
      path: { environmentId },
      body: { chatSpaceId: spaceId, cursor: entry ? '' : cursor, key: entry?.key ?? '',
        version: entry?.version ?? '', document, offset, delete: remove },
    })
  }

  async function run(action: () => Promise<void>) {
    setBusy(true)
    setFailed(false)
    setConfirm('')
    try {
      await action()
    } catch {
      setFailed(true)
    } finally {
      setBusy(false)
    }
  }

  async function list() {
    const page = await send()
    setEntries(previous => [...previous, ...page.entries])
    setCursor(page.cursor)
  }

  async function read(entry: IdeRecoveryEntryDTO, index: number) {
    const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
    let offset = 0
    let text = ''
    for (;;) {
      const part = await send(entry, index, offset)
      const bytes = Uint8Array.from(atob(part.content), ch => ch.charCodeAt(0))
      offset += bytes.length
      if (offset > 16 * 1024 * 1024 || (part.more && !bytes.length)) throw new Error('Invalid recovery chunk')
      text += decoder.decode(bytes, { stream: part.more })
      if (!part.more) {
        setCopy({ path: part.path, text, edited: false })
        return
      }
    }
  }

  function close() {
    if (copy?.edited && !window.confirm(t('ai.environment.ide.discardCopy'))) return
    setCopy(undefined)
    setEntries([])
    setCursor('')
    setOpen(false)
  }

  const title = t('ai.environment.ide.recovery')
  return <>
    {ready && <button type="button" onClick={() => { setOpen(true); void run(list) }}>{title}</button>}
    {open && <Dialog title={title} pending={busy} onClose={close}>
      <div className="ide-recovery">
        {busy && <p role="status">{t('ai.environment.ide.recoveryBusy')}</p>}
        {failed && <p role="alert">{t('ai.environment.ide.recoveryFailed')}</p>}
        {!busy && !failed && !entries.length && <p>{t('ai.environment.ide.noBackups')}</p>}
        {entries.map(entry => <section key={entry.key}>
          <strong>{entry.createdAt}</strong> {!entry.complete && t('ai.environment.ide.incomplete')}
          <div>{Array.from({ length: entry.documents }, (_, i) =>
            <button type="button" key={i} disabled={busy || !ready} onClick={() => {
              if (!copy?.edited || window.confirm(t('ai.environment.ide.discardCopy'))) void run(() => read(entry, i))
            }}>{t('ai.environment.ide.document', { index: i + 1 })}</button>)}
            {confirm === entry.key ? <>
              <button type="button" disabled={!ready} onClick={() => void run(async () => {
                await send(entry, 0, 0, true)
                setEntries(previous => previous.filter(item => item.key !== entry.key))
              })}>{t('ai.environment.ide.confirmDelete')}</button>
              <button type="button" onClick={() => setConfirm('')}>{t('ai.environment.ide.cancelDelete')}</button>
            </> : <button type="button" disabled={busy || !ready} onClick={() => setConfirm(entry.key)}>{t('ai.environment.ide.deleteBackup')}</button>}
          </div>
        </section>)}
        {cursor && <button type="button" disabled={busy || !ready} onClick={() => void run(list)}>{t('ai.environment.ide.moreBackups')}</button>}
        {copy && <>
          <label>{copy.path}<textarea rows={12} disabled={busy} spellCheck={false} value={copy.text}
            onChange={event => setCopy({ ...copy, text: event.target.value, edited: true })} /></label>
          <button type="button" onClick={() => download(copy)}>{t('ai.environment.ide.exportCopy')}</button>
        </>}
      </div>
    </Dialog>}
  </>
}
