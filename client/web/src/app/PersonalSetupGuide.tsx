import { Link, useLocation } from 'react-router'
import { useAiConsoleResourceQueries } from '@/features/catalog/useAiConsoleResourceQueries'
import { useI18n } from '@/shared/i18n'

export function PersonalSetupGuide() {
  const { t } = useI18n()
  const { state } = useLocation()
  const { resources, queries } = useAiConsoleResourceQueries({ providers: true, models: true, agents: true, tools: false })
  if (queries.agents.data == null || resources.agents.length > 0) return null

  return <section className="settings-card" aria-labelledby="personal-setup-title">
    <header className="settings-card-header">
      <h2 id="personal-setup-title">{t('settings.setup.title')}</h2>
      <p>{t('settings.setup.description')}</p>
    </header>
    <div className="settings-setup-actions">
      {queries.providers.data != null && resources.providers.length === 0 &&
        <Link className="btn-secondary" to="/settings/providers" replace state={state}>{t('ai.catalog.createProvider')}</Link>}
      {queries.models.data != null && resources.models.length === 0 && resources.providers.length > 0 &&
        <Link className="btn-secondary" to="/settings/models" replace state={state}>{t('ai.catalog.createModel')}</Link>}
      <Link className="btn-secondary" to="/settings/agents" replace state={state}>{t('ai.catalog.createAgent')}</Link>
    </div>
  </section>
}
