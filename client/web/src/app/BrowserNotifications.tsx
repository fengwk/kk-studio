import { useEffect } from 'react'
import { useNavigate } from 'react-router'
import { useAccount } from '@/features/account/account-context'
import { useApplicationEvents } from '@/platform/app-events'
import { request } from '@/shared/api/client'
import { interactionService } from '@/shared/api/interaction-service'
import { useI18n } from '@/shared/i18n'
import { interactionIdentity } from '@/shared/lib/interactions'
import { newNotificationInteractions, notificationEnabled, showBrowserNotification } from '@/shared/lib/browser-notifications'

export function BrowserNotifications() {
  const { user, expired } = useAccount()
  const events = useApplicationEvents()
  const navigate = useNavigate()
  const { t } = useI18n()
  useEffect(() => {
    if (!user || expired) return
    let generation = 0
    let since = Infinity
    let seen = new Set<string>()
    let queue = Promise.resolve()
    const reset = () => { generation++; since = Infinity; seen = new Set(); read(true) }
    const read = (baseline = false) => {
      const epoch = generation
      queue = queue.then(async () => {
        if (epoch !== generation || !notificationEnabled(user.id)) return
        const [page, threads] = await Promise.all([
          interactionService.listInteractions(null, null, 100),
          request('GET /api/harness/actor-threads', {}),
        ])
        if (epoch !== generation) return
        const fresh = baseline ? [] : newNotificationInteractions(seen, page.items, threads, user.id, since)
        if (baseline) since = page.nextCursor ? Infinity : Math.max(0, ...page.items.map(item => item.createdAt))
        page.items.forEach(item => seen.add(interactionIdentity(item)))
        for (const { item, thread } of fresh) {
          await showBrowserNotification(user.id, interactionIdentity(item), thread.name,
            item.type === 'APPROVAL' ? `${t('settings.notifications.approval')}: ${item.toolName}` : t('settings.notifications.question'),
            () => { void navigate(`/spaces/${encodeURIComponent(thread.chatSpaceId)}?thread=${encodeURIComponent(thread.threadId)}`) })
        }
      }).catch(error => { generation++; since = Infinity; seen = new Set(); console.error('Browser notification refresh failed', error) })
    }
    window.addEventListener('notification-preference-changed', reset)
    const storage = (event: StorageEvent) => {
      if (event.key === `kk-studio:notifications:${user.id}` || event.key === null) reset()
    }
    window.addEventListener('storage', storage)
    const connection = events.subscribeConnectionState(state => { if (state.status !== 'ready') reset() })
    const dispose = events.subscribe({ kind: 'interactions' }, {
      onSubscribed: reset, onResync: reset, onError: reset,
      onEvent: name => { if (name === 'changed') read() },
    })
    return () => {
      generation++; connection(); dispose()
      window.removeEventListener('notification-preference-changed', reset)
      window.removeEventListener('storage', storage)
    }
  }, [user, expired, events, navigate, t])
  return null
}
