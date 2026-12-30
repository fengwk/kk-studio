import { GitMerge } from 'lucide-react'
import { useId, useState } from 'react'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { TextArea } from '@/shared/ui/controls/TextArea'
import { Dialog } from '@/shared/ui/overlays/Dialog'

export const MERGE_INSTRUCTIONS_MAX = 8192

type MergeThread = { id: string; title: string; headEntryId?: string }

/** Builds an editable kk-cli merge request; execution remains an ordinary target-thread turn. */
export function ThreadMergePanel({
  targetThreadId,
  targetTitle,
  targetHeadEntryId,
  threads,
  workspaceMode,
  canMerge,
  onPrefill,
}: {
  targetThreadId: string
  targetTitle: string
  targetHeadEntryId?: string
  threads: readonly MergeThread[]
  workspaceMode?: 'MANAGED' | 'EXISTING'
  canMerge: boolean
  onPrefill: (prompt: string) => void
}) {
  const { t } = useI18n()
  const [open, setOpen] = useState(false)
  const candidates = threads.filter(thread => thread.id !== targetThreadId)
  if (workspaceMode !== 'MANAGED' || candidates.length === 0) return null
  return <>
    <div className="thread-merge-panel">
      <Button type="button" variant="secondary" size="compact" disabled={!canMerge} onClick={() => setOpen(true)}>
        <GitMerge size={14} aria-hidden="true" /> {t('chatSpace.mergeAction')}
      </Button>
    </div>
    {open && <MergeDialog
      targetTitle={targetTitle}
      targetHeadEntryId={targetHeadEntryId}
      candidates={candidates}
      onClose={() => setOpen(false)}
      onPrefill={prompt => { onPrefill(prompt); setOpen(false) }}
    />}
  </>
}

function MergeDialog({ targetTitle, targetHeadEntryId, candidates, onClose, onPrefill }: {
  targetTitle: string
  targetHeadEntryId?: string
  candidates: readonly MergeThread[]
  onClose: () => void
  onPrefill: (prompt: string) => void
}) {
  const { t } = useI18n()
  const id = useId()
  const [sourceId, setSourceId] = useState(candidates[0]?.id ?? '')
  const [instructions, setInstructions] = useState('')
  const source = candidates.find(item => item.id === sourceId)
  const sourceHead = source?.headEntryId
  const valid = Boolean(source && sourceHead && targetHeadEntryId && instructions.trim()) && instructions.length <= MERGE_INSTRUCTIONS_MAX
  function submit() {
    if (!valid || !source || !sourceHead || !targetHeadEntryId) return
    onPrefill([
      'Use the built-in kk-cli Skill to merge another Branch into this target Thread.',
      `Source Branch ID: ${source.id}`,
      `Source history head: ${sourceHead}`,
      `Target Thread ID: ${targetTitle}`,
      `Target history head: ${targetHeadEntryId}`,
      `Read-only comparison: thread workspace compare ${source.id} --head ${sourceHead}`,
      `Merge requirements: ${instructions.trim()}`,
      'Do not delete or modify the source Branch. Submit through the normal safe target Thread path.',
    ].join('\n'))
  }
  return <Dialog title={t('chatSpace.mergeTitle', { target: targetTitle })} onClose={onClose} initialFocusSelector="textarea">
    <div className="modal-body turn-cut-form">
      <p className="chat-space-space-hint">{t('chatSpace.mergeDirectionHint')}</p>
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${id}-source`} required>{t('chatSpace.mergeSource')}</FieldLabel>
        <Select id={`${id}-source`} aria-label={t('chatSpace.mergeSource')} value={sourceId}
          options={candidates.map(item => ({ value: item.id, label: item.title.trim() || item.id }))}
          onChange={setSourceId} />
      </div>
      {sourceHead && targetHeadEntryId ? <div className="thread-merge-cuts">
        <div><FieldLabel>{t('chatSpace.mergeSourceHead')}</FieldLabel><code className="thread-merge-head">{sourceHead}</code></div>
        <div><FieldLabel>{t('chatSpace.mergeTargetHead')}</FieldLabel><code className="thread-merge-head">{targetHeadEntryId}</code></div>
      </div> : <p className="chat-space-space-hint" role="status">{t('chatSpace.mergeMetadataUnavailable')}</p>}
      <div className="turn-cut-field">
        <FieldLabel htmlFor={`${id}-instructions`} required>{t('chatSpace.mergeInstructions')}</FieldLabel>
        <TextArea id={`${id}-instructions`} rows={4} value={instructions} maxLength={MERGE_INSTRUCTIONS_MAX}
          placeholder={t('chatSpace.mergeInstructionsPlaceholder')} onChange={event => setInstructions(event.target.value)} />
      </div>
      <div className="turn-cut-actions">
        <Button type="button" variant="secondary" onClick={onClose}>{t('shared.cancel')}</Button>
        <Button type="button" disabled={!valid} onClick={submit}>{t('chatSpace.mergeStart')}</Button>
      </div>
    </div>
  </Dialog>
}
