import { CodeXml } from 'lucide-react'
import { useI18n } from '@/shared/i18n'
import { IconButton } from '@/shared/ui/controls/IconButton'
import type { EnvironmentStatus } from '@/shared/api/generated/contracts'
import { useIdeWorkspace, type VsCodeTarget } from './ide-workspace-context'

export function IdeOpenButton({ environment, open }: {
  environment: { id: string; name: string; status: EnvironmentStatus }
  open: (target: VsCodeTarget, anchor: HTMLButtonElement) => void
}) {
  const ide = useIdeWorkspace()
  const { t } = useI18n()
  if (environment.status !== 'READY') return null
  const label = t('ai.environment.ide.open', { name: environment.name })
  return <IconButton className="environment-list__open" size="compact" label={label} title={label}
    onClick={({ currentTarget }) => {
      const target = ide.resolveTarget(environment.id)
      if (target) open(target, currentTarget)
    }}>
    <CodeXml size={16} aria-hidden="true" />
  </IconButton>
}
