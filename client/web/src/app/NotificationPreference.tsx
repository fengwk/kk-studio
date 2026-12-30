import { useEffect, useState } from 'react'
import { useAccount } from '@/features/account/account-context'
import { useI18n } from '@/shared/i18n'
import { notificationEnabled, notificationStorageKey, notificationSupport, setNotificationEnabled } from '@/app/browser-notifications'
import { Switch } from '@/shared/ui/controls/Switch'

export function NotificationPreference() {
  const { user } = useAccount()
  const { t } = useI18n()
  const [enabled, setEnabled] = useState(() => user ? notificationEnabled(user.id) : false)
  const [support, setSupport] = useState(notificationSupport)
  const [pending, setPending] = useState(false)
  const [storageFailed, setStorageFailed] = useState(false)
  const [requestFailed, setRequestFailed] = useState(false)
  const userId = user?.id
  useEffect(() => {
    if (!userId) return
    const sync = (event: StorageEvent) => {
      if (event.key !== null && event.key !== notificationStorageKey(userId)) return
      setEnabled(notificationEnabled(userId))
      setSupport(notificationSupport())
      setStorageFailed(false)
      setRequestFailed(false)
    }
    window.addEventListener('storage', sync)
    return () => window.removeEventListener('storage', sync)
  }, [userId])

  async function change(next: boolean) {
    if (!user) return
    setPending(true)
    setRequestFailed(false)
    try {
      const permission = next ? await Notification.requestPermission() : notificationSupport()
      setSupport(permission)
      const desired = next && permission === 'granted'
      const stored = setNotificationEnabled(user.id, desired)
      setEnabled(stored)
      setStorageFailed(desired && !stored)
    } catch {
      setNotificationEnabled(user.id, false)
      setEnabled(false)
      setRequestFailed(true)
    } finally { setPending(false) }
  }
  const reason = support === 'unsupported' ? 'settings.notifications.unsupported' : support === 'denied' ? 'settings.notifications.denied' : storageFailed ? 'settings.notifications.storage' : requestFailed ? 'settings.notifications.requestFailed' : null
  return <section className="settings-card">
    <header className="settings-card-header"><h2>{t('settings.notifications.title')}</h2></header>
    <Switch label={t('settings.notifications.title')} checked={enabled && support === 'granted'} disabled={pending || support === 'unsupported' || support === 'denied'}
      aria-describedby={reason ? 'notification-reason' : undefined} onChange={next => { void change(next) }} />
    {reason && <p id="notification-reason">{t(reason)}</p>}
  </section>
}
