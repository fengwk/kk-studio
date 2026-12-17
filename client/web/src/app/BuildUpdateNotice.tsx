import { useApplicationEventConnectionState } from '@/platform/app-events'
import { Button } from '@/shared/ui/controls/Button'
import { useI18n } from '@/shared/i18n'
import './build-update.css'

export function BuildUpdateNotice() {
  const connection = useApplicationEventConnectionState()
  const { t } = useI18n()
  if (connection.reason?.kind !== 'version-changed') return null

  return (
    <div className="build-update-notice" role="alert" aria-live="assertive">
      <p>{t('build.versionChanged')}</p>
      <Button onClick={() => window.location.reload()}>{t('build.refresh')}</Button>
    </div>
  )
}
