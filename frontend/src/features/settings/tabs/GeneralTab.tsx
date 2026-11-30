import { useI18n } from '@/shared/i18n'
import { KeyboardShortcutList } from '@/shared/shortcuts/KeyboardShortcutList'

/**
 * General tab：快捷键列表。
 * 不触达 server system settings 聚合。
 */
export function GeneralTab() {
  const { t } = useI18n()
  return (
    <div className="settings-section-stack">
      <section className="settings-card" aria-labelledby="settings-shortcuts-title">
        <header className="settings-card-header">
          <h2 id="settings-shortcuts-title">{t('settings.shortcuts.title')}</h2>
        </header>
        <KeyboardShortcutList />
      </section>
    </div>
  )
}
