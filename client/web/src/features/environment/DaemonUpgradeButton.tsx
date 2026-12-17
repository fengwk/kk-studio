import { useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { Button } from '@/shared/ui/controls/Button'
import { ConfirmActionModal } from '@/shared/ui/overlays/ConfirmActionModal'
import { environmentService } from './environment-service'
import { isEnvironmentRuntimeUnavailableError } from './environment-utils'

/** An in-place update entry for a caller that has verified Environment ownership. */
export function DaemonUpgradeButton({ environmentId, name }: { environmentId: string; name: string }) {
  const { t } = useI18n()
  const cache = useQueryClient()
  const [confirm, setConfirm] = useState(false)
  const update = useMutation({
    mutationFn: () => environmentService.startEnvironmentUpdate(environmentId),
    onSuccess: ({ runtimeStatus }) => {
      cache.setQueryData(queryKeys.environments.runtime(environmentId), runtimeStatus)
      setConfirm(false)
      void cache.invalidateQueries({ queryKey: queryKeys.environments.all })
    },
  })
  const label = t('ai.environment.update')
  const status = update.data?.commandStatus
  const statusKey = status === 'IN_PROGRESS' ? 'ai.environment.update.inProgress'
    : status === 'SENT_UNCONFIRMED' ? 'ai.environment.update.sentUnconfirmed' : 'ai.environment.update.current'
  return (
    <div>
      {status == null ? (
        <Button variant="secondary" size="compact" onClick={() => { update.reset(); setConfirm(true) }}>{label}</Button>
      ) : (
        <span role="status">{t(statusKey)}</span>
      )}
      {confirm ? (
        <ConfirmActionModal
          className="modal-touch-target"
          modal={{
            title: label,
            description: t('ai.environment.updateConfirm', { name }),
            confirmLabel: label,
            icon: 'refresh',
            error: update.error == null ? null : isEnvironmentRuntimeUnavailableError(update.error)
              ? t('ai.environment.runtime.unavailable') : update.error.message,
            onConfirm: () => update.mutate(),
          }}
          pending={update.isPending}
          onClose={() => setConfirm(false)}
        />
      ) : null}
    </div>
  )
}
