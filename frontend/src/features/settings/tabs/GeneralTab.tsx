import { type AppLocale, useI18n } from '@/shared/i18n'
import { KeyboardShortcutList } from '@/shared/shortcuts/KeyboardShortcutList'
import { Select } from '@/shared/ui/controls/Select'
import { SettingsCard } from '../settings-primitives'

const languageOptions = [
  { value: 'en-US', label: 'English' },
  { value: 'zh-CN', label: '简体中文' },
] satisfies { value: AppLocale; label: string }[]

/**
 * General tab：界面语言选择和快捷键列表。
 * 不触达 server system settings 聚合。
 */
export function GeneralTab() {
  const { locale, setLocale, t } = useI18n()
  return (
    <div className="settings-section-stack">
      {/* The card title names its only control. */}
      <SettingsCard title={t('settings.language.title')}>
        <Select
          aria-label={t('settings.language.title')}
          value={locale}
          options={languageOptions}
          onChange={(value) => setLocale(value as AppLocale)}
        />
      </SettingsCard>
      <section className="settings-card" aria-labelledby="settings-shortcuts-title">
        <header className="settings-card-header">
          <h2 id="settings-shortcuts-title">{t('settings.shortcuts.title')}</h2>
        </header>
        <KeyboardShortcutList />
      </section>
    </div>
  )
}
