import {
  ArrowLeft, Bot, Server, Boxes, Cable, Cpu, Database, FolderSync, Globe, Info, Monitor, Network,
  Package, PanelsTopLeft, Plug, Settings2, ShieldCheck, SlidersHorizontal, Users, type LucideIcon,
} from 'lucide-react'
import { PageHeading } from '@/shared/ui/layout/PageHeading'
import { version } from '../../package.json'
import { Link, Navigate, useLocation, useNavigate, useParams } from 'react-router'
import { CatalogPage } from '@/features/catalog/CatalogPage'
import { McpPage } from '@/features/mcp/McpPage'
import { EnvironmentsPage } from '@/features/environment/EnvironmentsPage'
import { PluginsTab } from '@/features/extensions/PluginsTab'
import { SkillsPage } from '@/features/skills/SkillsPage'
import { UsersPage } from '@/features/account/UsersPage'
import { GeneralTab } from '@/features/settings/tabs/GeneralTab'
import { SettingsToolbar } from '@/features/settings/SettingsToolbar'
import { SystemSettingsSchemaRenderer } from '@/features/settings/SystemSettingsSchemaRenderer'
import { SyncTab } from '@/features/settings/sync/SyncTab'
import { useSystemSettingsEditor } from '@/features/settings/useSystemSettingsEditor'
import { NotificationPreference } from './NotificationPreference'
import { PersonalSetupGuide } from './PersonalSetupGuide'
import { useAccount } from '@/features/account/account-context'
import { OverlayHost } from '@/platform/workbench/WorkbenchSlots'
import { ConflictPresenter } from '@/shared/conflict/ConflictPresenter'
import { requireTranslationKey, useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { Select } from '@/shared/ui/controls/Select'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { useUnsavedChangesConfirmation } from '@/shared/ui/overlays/useUnsavedChangesConfirmation'
import '@/shared/ui/layout/list-row.css'
import '@/features/settings/settings.css'
import './SettingsRoute.css'

const sectionIcons: Readonly<Record<string, LucideIcon>> = {
  preferences: PanelsTopLeft, agents: Bot, models: Boxes, providers: Cable, environments: Monitor,
  skills: Package, mcp: Server, plugins: Plug, sync: FolderSync, general: Info, users: Users, aiRuntime: Cpu, tool: ShieldCheck,
  environment: SlidersHorizontal, backendNetwork: Globe, storageMedia: Database, mux: Network, advanced: Settings2,
}

const catalogSections = ['agents', 'models', 'providers'] as const

export function SettingsRoute({ reloadPage = () => window.location.reload() }: { reloadPage?: () => void } = {}) {
  const { section = 'preferences' } = useParams()
  const location = useLocation()
  const navigate = useNavigate()
  const { user } = useAccount()
  const { t } = useI18n()
  const admin = user?.role === 'ADMIN'
  const editor = useSystemSettingsEditor(admin)
  const serverSections = editor.schema?.sections ?? []
  const from = (location.state as { from?: string } | null)?.from
  const backTo = from?.startsWith('/') && !from.startsWith('//') && !from.startsWith('/settings/') ? from : '/'
  const leave = () => navigate(backTo, { replace: true })
  const { requestClose, confirmation } = useUnsavedChangesConfirmation(editor.dirty, editor.saving, leave)
  const groups = [
    { title: t('settings.groups.interface'), options: [{ value: 'preferences', label: t('settings.sections.preferences') }] },
    { title: t('settings.groups.personal'), options: [
      ...catalogSections.map(value => ({ value, label: t(`settings.sections.${value}`) })),
      { value: 'skills', label: t('settings.sections.skills') },
      { value: 'mcp', label: t('ai.environment.mcp.servers') },
      { value: 'environments', label: t('settings.sections.environments') },
      { value: 'plugins', label: t('settings.tabs.plugins') },
      { value: 'sync', label: t('settings.tabs.sync') },
    ] },
    ...(admin ? [
      { title: t('settings.groups.system'), options: [
        { value: 'general', label: t('settings.tabs.general') },
        { value: 'users', label: t('settings.sections.users') },
        ...serverSections.map((item) => ({ value: item.key, label: t(requireTranslationKey(item.labelKey)) })),
      ] },
    ] : []),
  ]
  const options = groups.flatMap((group) => group.options)
  const current = options.find((option) => option.value === section)
  const error = editor.loadError ?? editor.schemaError
  if (!current && (!admin || (!editor.loading && !error))) {
    return <Navigate to="/settings/preferences" state={location.state} replace />
  }
  const back = <IconButton className="settings-back" label={t('settings.back')} onClick={requestClose}><ArrowLeft aria-hidden="true" /></IconButton>
  const category = t('settings.categories')
  const selected = serverSections.find((item) => item.key === section)
  const scope = catalogSections.find(value => value === section)
  const hasResourceHeading = scope !== undefined || section === 'skills' || section === 'mcp' || section === 'environments'
  let content
  if (section === 'preferences') content = <div className="settings-section-stack">
    <PersonalSetupGuide />
    <GeneralTab />
    <NotificationPreference key={user?.id} />
  </div>
  else if (scope) content = <CatalogPage scope={scope}><OverlayHost /></CatalogPage>
  else if (section === 'skills') content = <SkillsPage />
  else if (section === 'mcp') content = <McpPage />
  else if (section === 'environments') content = <EnvironmentsPage />
  else if (section === 'users') content = <UsersPage />
  else if (section === 'plugins') content = <PluginsTab />
  else if (section === 'sync') content = <SyncTab />
  else if (error) content = <StateBlock title={error} tone="danger" action={<Button onClick={editor.retryLoad}>{t('settings.retry')}</Button>} />
  else if (section === 'general') content = <section className="settings-card settings-deployment">
    <header className="settings-card-header"><h2>{t('settings.about.title')}</h2></header>
    <dl><div><dt>{t('settings.about.version')}</dt><dd>{version}</dd></div>
      <div><dt>{t('settings.about.deploymentAddress')}</dt><dd>{window.location.origin}</dd></div></dl>
  </section>
  else if (!editor.draft || !selected) content = <LoadingIndicator label={t('settings.loading')} />
  else content = <div className="settings-section-stack">
    <SettingsToolbar editor={editor} />
    <fieldset className="settings-editor-fields" disabled={editor.saving}>
      <SystemSettingsSchemaRenderer schema={{ sections: [selected] }} draft={editor.draft} fieldErrors={editor.fieldErrors} onChange={editor.updateDraft} />
    </fieldset>
  </div>

  return <main className="settings-route">
    <nav className="settings-route-nav" aria-label={category}>
      <div className="settings-nav-title">{back}<strong>{t('chatSpace.settings')}</strong></div>
      {groups.map((group) => <div key={group.title}>
        <h2>{group.title}</h2>
        {group.options.map(({ value, label }) => {
          const Icon = sectionIcons[value] ?? Settings2
          return <Link to={`/settings/${value}`} state={location.state} replace key={value} aria-current={value === section ? 'page' : undefined}
            className="ui-list-row" data-ui-focus="row"><Icon aria-hidden="true" /><span className="ui-list-row-label">{label}</span></Link>
        })}
      </div>)}
    </nav>
    <div className="settings-route-mobile">
      {back}
      <Select touch aria-label={category} value={section} options={options} onChange={(value) => navigate(`/settings/${value}`, { state: location.state, replace: true })} />
    </div>
    <section key={section} className="settings-route-content" aria-label={t('settings.content')}>
      <div className="settings-page-frame" data-inventory={(hasResourceHeading || section === 'plugins' || section === 'users') || undefined}>
        {!hasResourceHeading && current && <PageHeading title={current.label} />}
        {section === 'preferences' && admin && error && <StateBlock title={error} tone="danger" action={<Button onClick={editor.retryLoad}>{t('settings.retry')}</Button>} />}
        {content}
      </div>
    </section>
    {confirmation}
    <ConflictPresenter className="modal-touch-target" conflict={editor.conflict} onRefresh={reloadPage} onClose={editor.dismissConflict} />
  </main>
}
