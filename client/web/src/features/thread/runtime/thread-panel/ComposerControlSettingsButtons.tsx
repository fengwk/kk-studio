import { Bot, ChevronDown } from 'lucide-react'
import { Button } from '@/shared/ui/controls/Button'
import { useI18n } from '@/shared/i18n'
import type {
  ThreadComposerControlMenu,
  ThreadComposerSettingsInput,
} from '@/features/thread/runtime/thread-panel/thread-composer-control-types'

export function ComposerControlSettingsButtons({
  settings,
  menu,
  disabled,
  modelEnabled,
  modelLabel,
  onMenuChange,
}: {
  settings: ThreadComposerSettingsInput
  menu: ThreadComposerControlMenu
  disabled: boolean
  modelEnabled: boolean
  modelLabel: string
  onMenuChange: (menu: ThreadComposerControlMenu, restoreComposerFocus?: boolean) => void
}) {
  const { t } = useI18n()
  const settingsStatus = settings.status ?? null
  const modelExpanded = menu === 'model' || menu === 'variant'
  return (
    <>
      <div className="thread-composer-controls-left">
        {settings.agent ? (
          <Button
            variant="secondary"
            size="compact"
            className="thread-composer-control thread-composer-agent-control"
            data-ui-focus="control"
            aria-label={settings.agent.label}
            aria-haspopup="listbox"
            aria-expanded={menu === 'agent'}
            disabled={disabled || settings.agent.disabled}
            onClick={() => onMenuChange(menu === 'agent' ? null : 'agent')}
          >
            <Bot aria-hidden="true" />
            <span>{settings.agent.label}</span>
            <ChevronDown aria-hidden="true" />
          </Button>
        ) : null}
        {settingsStatus === 'pending' ? (
          <span
            className="thread-composer-settings-status"
            data-settings-status="pending"
            title={t('ai.runtime.composer.settingsPendingTitle')}
          >
            {t('ai.runtime.composer.settingsPendingLabel')}
          </span>
        ) : null}
      </div>
      <div className="thread-composer-controls-right">
        <Button
          variant="secondary"
          size="compact"
          className="thread-composer-control thread-composer-model-control"
          data-ui-focus="control"
          title={modelLabel}
          aria-label={`${t(settings.isLocal || settings.localModel != null
            ? 'ai.runtime.composer.localModelEffort'
            : 'ai.runtime.composer.modelVariant')}: ${modelLabel}`}
          aria-haspopup="listbox"
          aria-expanded={modelExpanded}
          disabled={disabled || settings.showModel === false || !modelEnabled}
          onClick={() => onMenuChange(modelExpanded ? null : 'model')}
        >
          <span>{modelLabel}</span>
          <ChevronDown aria-hidden="true" />
        </Button>
      </div>
    </>
  )
}
