import { useEffect, useId } from 'react'
import { useQuery } from '@tanstack/react-query'
import type { WorkspaceMode } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { FieldLabel } from '@/shared/ui/controls/FieldLabel'
import { Select } from '@/shared/ui/controls/Select'
import { HostDirectoryField } from './HostDirectoryField'
import { workspaceCapabilityQuery } from './queries'
import './session-create.css'

/** Shared MANAGED/EXISTING selector: managed sends no path, existing requires a host-confirmed absolute path. */
export function WorkspaceDirectoryFields({ spaceId, environmentId, directoryEnvironmentId = environmentId, resetKey, workspaceMode, cwd, disabled, onChange }: {
  spaceId: string
  environmentId: string
  directoryEnvironmentId?: string
  resetKey?: string | number
  workspaceMode: WorkspaceMode
  cwd: string
  disabled?: boolean
  onChange: (next: { workspaceMode: WorkspaceMode; cwd: string }) => void
}) {
  const { t } = useI18n()
  const id = useId()
  const capability = useQuery(workspaceCapabilityQuery(spaceId, environmentId))
  const unsupported = capability.isSuccess && !capability.data.available

  useEffect(() => {
    if (unsupported && workspaceMode === 'MANAGED') {
      onChange({ workspaceMode: 'EXISTING', cwd })
    }
  }, [cwd, onChange, unsupported, workspaceMode])

  return <div className="workspace-directory-fields">
    <div className="session-create-field session-create-wide">
      <FieldLabel htmlFor={`${id}-mode`} required>{t('chatSpace.workspaceMode')}</FieldLabel>
      <Select id={`${id}-mode`} aria-label={t('chatSpace.workspaceMode')} required value={workspaceMode}
        disabled={disabled || !environmentId}
        options={[
          { value: 'MANAGED', label: t('chatSpace.workspaceManaged'), disabled: unsupported },
          { value: 'EXISTING', label: t('chatSpace.workspaceExisting') },
        ]}
        onChange={value => onChange({ workspaceMode: value as WorkspaceMode, cwd })} />
      {unsupported && <p className="chat-space-space-hint" role="status">{t('chatSpace.workspaceManagedUnavailable')}</p>}
      {capability.isError && <p className="chat-space-space-hint" role="status">{t('chatSpace.workspaceCapabilityFailed')}</p>}
    </div>
    {workspaceMode === 'EXISTING' && <div className="session-create-field session-create-wide">
      <FieldLabel htmlFor={`${id}-cwd`} required>{t('chatSpace.scheduleCwd')}</FieldLabel>
      <HostDirectoryField key={`${environmentId}:${resetKey ?? ''}`} id={`${id}-cwd`} label={t('chatSpace.scheduleCwd')} spaceId={spaceId}
        environmentId={directoryEnvironmentId || undefined} value={cwd} disabled={disabled || !directoryEnvironmentId}
        onChange={nextCwd => onChange({ workspaceMode: 'EXISTING', cwd: nextCwd })} />
    </div>}
  </div>
}
