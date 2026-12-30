import { AppWindow, CodeXml, PanelRightOpen } from 'lucide-react'
import type { OpenTarget, PaneOpenTarget } from '@/features/chat-space/pane-target'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import { isIdeDirectory } from './ide-session-state'
import { ideTabHref } from './ide-tab-link'
import { useOptionalIdeWorkspace } from './ide-workspace-context'

export function IdeOpenButton({ environmentId, spaceId, directory, open, openBeside }: {
  environmentId: string
  spaceId: string
  directory?: string
  open: OpenTarget
  openBeside?: (target: PaneOpenTarget) => void
}) {
  const ide = useOptionalIdeWorkspace()
  const { t } = useI18n()
  const environment = ide?.environments.find(item => item.id === environmentId)
  if (!ide || environment?.status !== 'READY' || (directory !== undefined && !isIdeDirectory(directory))) return null
  const label = t('ai.environment.ide.open', { name: environment.name })
  return <>
    <IconButton size="compact" label={label} title={label} onClick={({ currentTarget }) => {
      const target = ide.resolveTarget(environmentId, directory)
      if (target) open(target, currentTarget)
    }}><CodeXml size={16} aria-hidden="true" /></IconButton>
    <IconButton size="compact" label={t('ai.environment.ide.openBeside')} title={t('ai.environment.ide.openBeside')}
      onClick={({ currentTarget }) => {
        const target = ide.resolveTarget(environmentId, directory)
        if (target) {
          if (openBeside) openBeside(target)
          else open(target, currentTarget, 'beside')
        }
      }}><PanelRightOpen size={16} aria-hidden="true" /></IconButton>
    <IconButton size="compact" label={t('ai.environment.ide.openTab')} title={t('ai.environment.ide.openTab')}
      onClick={() => window.open(ideTabHref(spaceId, environmentId, directory), '_blank', 'noopener,noreferrer')}>
      <AppWindow size={16} aria-hidden="true" />
    </IconButton>
  </>
}
