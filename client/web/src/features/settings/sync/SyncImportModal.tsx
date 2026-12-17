import { useState } from 'react'
import { Button } from '@/shared/ui/controls/Button'
import { Checkbox } from '@/shared/ui/controls/Checkbox'
import { Dialog } from '@/shared/ui/overlays/Dialog'
import { useI18n } from '@/shared/i18n'
import { configSyncService } from '@/features/settings/config-sync-service'
import {
  configSyncErrorMessage,
  configSyncImportMode,
  configSyncKindLabelKey,
} from '@/features/settings/sync/config-sync-utils'
import type {
  ConfigSyncImportCheckDTO,
  ConfigSyncImportResultDTO,
  ConfigSyncKind,
} from '@/shared/api/generated/contracts'

interface SyncImportModalProps {
  fileName: string
  yaml: string
  preview: ConfigSyncImportCheckDTO
  onClose: () => void
  onImported: () => void
}

/** 导入预览只展示新增项、同名冲突、跳过项与待配置凭据，不显示 YAML 正文。 */
export function SyncImportModal({
  fileName,
  yaml,
  preview,
  onClose,
  onImported,
}: SyncImportModalProps) {
  const { t } = useI18n()
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [result, setResult] = useState<ConfigSyncImportResultDTO | null>(null)
  const [keepExisting, setKeepExisting] = useState(false)
  const mode = configSyncImportMode(preview)
  const kindLabel = (kind: ConfigSyncKind): string => t(configSyncKindLabelKey(kind))
  const importBlocked = preview.conflicts.length > 0 && !keepExisting

  const handleImport = async (allowPartial: boolean) => {
    if (pending || importBlocked) return
    setPending(true)
    setError(null)
    try {
      const response = await configSyncService.importConfig(
        yaml,
        allowPartial,
        keepExisting,
        keepExisting ? preview.conflicts : [],
      )
      setResult(response)
      if (response.imported.length > 0) {
        onImported()
      }
    } catch (importError) {
      setError(configSyncErrorMessage(importError, t('settings.sync.import.failed')))
    } finally {
      setPending(false)
    }
  }

  const executeButton = () => {
    if (mode === 'empty') {
      return null
    }
    const partial = mode === 'partial'
    const labelKey = partial
      ? 'settings.sync.import.confirmPartial'
      : 'settings.sync.import.confirm'
    return (
      <Button
        onClick={() => {
          void handleImport(partial)
        }}
        loading={pending}
        disabled={importBlocked}
      >
        {pending ? t('settings.sync.import.importing') : t(labelKey)}
      </Button>
    )
  }

  return (
    <Dialog
      className="settings-sync-modal modal-touch-target"
      title={t('settings.sync.import.title')}
      pending={pending}
      onClose={onClose}
    >
      <div className="modal-body settings-sync-modal-body">
        {result ? (
          <ImportResult result={result} kindLabel={kindLabel} />
        ) : (
          <>
            <p className="settings-hint">{t('settings.sync.import.previewHint')}</p>
            <p className="settings-sync-file-name">
              {t('settings.sync.import.fileName', { name: fileName })}
            </p>
            <ImportPreview preview={preview} mode={mode} kindLabel={kindLabel} />
            {preview.conflicts.length > 0 ? (
              <section className="settings-sync-result-section" data-state="partial">
                <Checkbox
                  checked={keepExisting}
                  disabled={pending || mode === 'empty'}
                  onChange={setKeepExisting}
                  label={t('settings.sync.import.keepExisting')}
                />
              </section>
            ) : null}
          </>
        )}
        {error ? (
          <div className="settings-error-banner" role="alert">
            {error}
          </div>
        ) : null}
      </div>
      <div className="modal-footer">
        {result ? (
          <Button onClick={onClose}>{t('shared.close')}</Button>
        ) : (
          <>
            <Button variant="secondary" onClick={onClose} disabled={pending}>
              {t('shared.cancel')}
            </Button>
            {executeButton()}
          </>
        )}
      </div>
    </Dialog>
  )
}

function ImportPreview({
  preview,
  mode,
  kindLabel,
}: {
  preview: ConfigSyncImportCheckDTO
  mode: ReturnType<typeof configSyncImportMode>
  kindLabel: (kind: ConfigSyncKind) => string
}) {
  const { t } = useI18n()

  return (
    <div className="settings-sync-preview" data-mode={mode}>
      {mode === 'empty' ? (
        <p className="settings-hint" role="status">
          {t('settings.sync.import.nothingUsable')}
        </p>
      ) : (
        <RefList
          heading={t('settings.sync.import.createdHeading')}
          state="created"
          refs={preview.created}
          kindLabel={kindLabel}
        />
      )}
      {preview.conflicts.length > 0 ? (
        <RefList
          heading={t('settings.sync.import.conflictsHeading')}
          state="partial"
          refs={preview.conflicts}
          kindLabel={kindLabel}
        />
      ) : null}
      {preview.skipped.length > 0 ? (
        <div className="settings-sync-result-section" data-state="partial">
          <h3>{t('settings.sync.import.previewSkippedHeading')}</h3>
          <ul className="settings-sync-result-list">
            {preview.skipped.map((entry, index) => (
              <li key={`${entry.kind}:${entry.name}:${index}`}>
                {entry.kind ? `${kindLabel(entry.kind)}: ` : ''}
                {entry.name} — {entry.reason}
              </li>
            ))}
          </ul>
        </div>
      ) : null}
      {preview.credentialsRequired.length > 0 ? (
        <CredentialList refs={preview.credentialsRequired} kindLabel={kindLabel} />
      ) : null}
    </div>
  )
}

function RefList({
  heading,
  state,
  refs,
  kindLabel,
}: {
  heading: string
  state: 'created' | 'partial'
  refs: ConfigSyncImportCheckDTO['created']
  kindLabel: (kind: ConfigSyncKind) => string
}) {
  if (refs.length === 0) {
    return null
  }
  return (
    <div className="settings-sync-result-section" data-state={state}>
      <h3>{heading}</h3>
      <ul className="settings-sync-result-list">
        {refs.map((ref) => (
          <li key={`${ref.kind}:${ref.name}`}>
            {kindLabel(ref.kind)}: {ref.name}
          </li>
        ))}
      </ul>
    </div>
  )
}

function CredentialList({
  refs,
  kindLabel,
}: {
  refs: ConfigSyncImportCheckDTO['credentialsRequired']
  kindLabel: (kind: ConfigSyncKind) => string
}) {
  const { t } = useI18n()
  return (
    <div className="settings-sync-result-section" data-state="partial">
      <h3>{t('settings.sync.import.credentialsRequiredHeading')}</h3>
      <RefItems refs={refs} kindLabel={kindLabel} />
    </div>
  )
}

function RefItems({
  refs,
  kindLabel,
}: {
  refs: Array<{ kind: ConfigSyncKind; name: string }>
  kindLabel: (kind: ConfigSyncKind) => string
}) {
  return (
    <ul className="settings-sync-result-list">
      {refs.map((ref) => (
        <li key={`${ref.kind}:${ref.name}`}>
          {kindLabel(ref.kind)}: {ref.name}
        </li>
      ))}
    </ul>
  )
}

function ImportResult({
  result,
  kindLabel,
}: {
  result: ConfigSyncImportResultDTO
  kindLabel: (kind: ConfigSyncKind) => string
}) {
  const { t } = useI18n()
  const partial = result.skipped.length > 0

  return (
    <div className="settings-sync-result" data-state={partial ? 'partial' : 'success'}>
      <div className="settings-sync-result-section">
        <h3>{t('settings.sync.import.importedHeading')}</h3>
        {result.imported.length > 0 ? (
          <RefItems refs={result.imported} kindLabel={kindLabel} />
        ) : (
          <p className="settings-hint">{t('settings.sync.import.nothingImported')}</p>
        )}
      </div>
      {result.skipped.length > 0 ? (
        <div className="settings-sync-result-section" data-state="partial">
          <h3>{t('settings.sync.import.skippedHeading')}</h3>
          <ul className="settings-sync-result-list">
            {result.skipped.map((entry, index) => (
              <li key={`${entry.kind}:${entry.name}:${index}`}>
                {entry.kind ? `${kindLabel(entry.kind)}: ` : ''}
                {entry.name} — {entry.reason}
              </li>
            ))}
          </ul>
        </div>
      ) : null}
      {result.credentialsRequired.length > 0 ? (
        <div className="settings-sync-result-section" data-state="partial">
          <h3>{t('settings.sync.import.credentialsRequiredHeading')}</h3>
          <RefItems refs={result.credentialsRequired} kindLabel={kindLabel} />
        </div>
      ) : null}
    </div>
  )
}
