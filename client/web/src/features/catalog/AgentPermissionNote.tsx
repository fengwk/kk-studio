import { useI18n } from '@/shared/i18n'
import { agentPermissionMode } from './agent-permissions'
import './agent-permission-note.css'

export function AgentPermissionNote({ args, probed }: { args: readonly string[]; probed?: string | null }) {
  const { t } = useI18n()
  const mode = agentPermissionMode(args, probed)
  if (!mode) return null
  const text = mode === 'bypass' ? t('ai.catalog.permission.bypass')
    : mode === 'prompts_denied' ? t('ai.catalog.permission.promptsDenied')
      : mode === 'native' ? t('ai.catalog.permission.native') : mode
  return <span className={`agent-permission-note${mode === 'bypass' ? ' is-warning' : ''}`}>{text}</span>
}
