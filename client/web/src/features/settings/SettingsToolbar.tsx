import { useI18n, type TranslationKey } from '@/shared/i18n'
import { Panel } from '@/shared/ui/layout/Panel'
import { Toolbar } from '@/shared/ui/layout/Toolbar'
import type { SystemSettingsEditor } from '@/features/settings/useSystemSettingsEditor'
import type { DraftValidationReason } from '@/features/settings/system-settings-draft'
import { Button } from '@/shared/ui/controls/Button'

const DRAFT_ERROR_KEYS: Record<DraftValidationReason, TranslationKey> = {
  blankToolName: 'settings.error.permissionToolNameRequired',
  duplicateToolName: 'settings.error.permissionDuplicateToolName',
  blankPattern: 'settings.error.permissionPatternRequired',
  emptyNumericField: 'settings.error.numericFieldRequired',
  muxUdpPortOutOfRange: 'settings.error.muxUdpPortOutOfRange',
  httpStatusNotInteger: 'settings.error.httpStatusNotInteger',
  httpStatusOutOfRange: 'settings.error.httpStatusOutOfRange',
  httpStatusDuplicate: 'settings.error.httpStatusDuplicate',
}

/**
 * 聚合编辑工具条：loading/error/dirty/saving 状态与 Save/Reset。
 * 只有 server tab 需要展示（draft 来自 server 权威聚合）。
 */
export function SettingsToolbar({ editor }: { editor: SystemSettingsEditor }) {
  const { t } = useI18n()
  const draftError = editor.draftError ? t(DRAFT_ERROR_KEYS[editor.draftError]) : null
  const banner = draftError ?? editor.saveError

  return (
    <Panel className="settings-toolbar" aria-label={t('settings.toolbar.ariaLabel')}>
      {banner ? (
        <div
          className="settings-error-banner"
          role="alert"
          data-kind="error"
        >
          {banner}
        </div>
      ) : null}
      <Toolbar>
        <span className="settings-dirty" data-dirty={editor.dirty}>
          {editor.dirty ? t('settings.unsavedChanges') : t('settings.allSaved')}
        </span>
        <Button
          variant="primary"
          disabled={!editor.dirty}
          loading={editor.saving}
          onClick={() => {
            void editor.save()
          }}
        >
          {editor.saving ? t('settings.saving') : t('settings.save')}
        </Button>
        <Button
          variant="secondary"
          disabled={!editor.dirty || editor.saving}
          onClick={editor.reset}
        >
          {t('settings.reset')}
        </Button>
      </Toolbar>
    </Panel>
  )
}
