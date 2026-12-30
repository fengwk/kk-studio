import { useEffect } from 'react'
import { useNavigate } from 'react-router'
import { useAccount } from '@/features/account/account-context'
import { useApplicationEvents } from '@/platform/app-events'
import type { HarnessActorThreadDTO } from '@/shared/api/generated/contracts'
import { request } from '@/shared/api/client'
import { pageIdentity } from '@/shared/api/session-expiry'
import { interactionService } from '@/shared/api/interaction-service'
import { translate as t } from '@/shared/i18n'
import { interactionIdentity } from '@/shared/lib/interactions'
import { newExecutionNotifications, newNotificationInteractions, notificationEnabled, notificationStorageKey, showBrowserNotification } from '@/app/browser-notifications'

export function BrowserNotifications() {
  const { user, expired } = useAccount()
  const events = useApplicationEvents()
  const navigate = useNavigate()
  useEffect(() => {
    if (!user || expired) return
    const account = pageIdentity
    const enabled = () => account === pageIdentity && notificationEnabled(user.id)
    let interactionsGen = 0
    let interactionsBaselineReady = false
    let since = 0
    let cursor: string | null = null
    let seen = new Set<string>()
    let queue = Promise.resolve()
    let executionsGen = 0
    let executionsBaselineReady = false
    let executions: ReturnType<typeof newExecutionNotifications>['next'] = new Map()
    let executionQueue = Promise.resolve()
    let pendingThreads: Promise<HarnessActorThreadDTO[]> | null = null
    let disconnected = false
    const threadsRead = () => {
      if (!pendingThreads) {
        const pending = request('GET /api/harness/actor-threads', {}).finally(() => {
          if (pendingThreads === pending) pendingThreads = null
        })
        pendingThreads = pending
      }
      return pendingThreads
    }
    const invalidateInteractions = () => {
      interactionsGen++
      queue = Promise.resolve()
      interactionsBaselineReady = false
      since = 0
      cursor = null
      seen = new Set()
    }
    const invalidateExecutions = () => {
      executionsGen++
      executionQueue = Promise.resolve()
      executionsBaselineReady = false
      executions.clear()
    }
    const invalidateAll = () => {
      pendingThreads = null
      invalidateInteractions()
      invalidateExecutions()
    }
    const readExecutions = (baseline = false) => {
      if (!enabled()) return
      const epoch = executionsGen
      const active = () => epoch === executionsGen && enabled()
      executionQueue = executionQueue.then(async () => {
        if (!active()) return
        const isBaseline = baseline || !executionsBaselineReady
        const threads = await threadsRead()
        if (!active()) return
        const result = newExecutionNotifications(isBaseline ? new Map() : executions, threads, user.id)
        executions = result.next
        executionsBaselineReady = true
        for (const thread of result.notify) {
          if (!active()) return
          const last = thread.lastExecution!
          await showBrowserNotification(user.id, `execution:${last.endEntryId}`, thread.name,
            t(last.outcome === 'FAILED' ? 'settings.notifications.failed' : 'settings.notifications.completed'),
            () => { void navigate(`/spaces/${encodeURIComponent(thread.chatSpaceId)}?thread=${encodeURIComponent(thread.threadId)}`) }, active)
        }
      }).catch(error => {
        if (epoch === executionsGen) invalidateExecutions()
        console.error('Execution notification refresh failed', error)
      })
    }
    const readInteractions = (baseline = false) => {
      if (!enabled()) return
      const epoch = interactionsGen
      const active = () => epoch === interactionsGen && enabled()
      queue = queue.then(async () => {
        if (!active()) return
        const isBaseline = baseline || !interactionsBaselineReady
        const [firstPage, threads] = await Promise.all([
          interactionService.listInteractions(null, cursor, 100), threadsRead(),
        ])
        let page = firstPage
        // The server returns oldest first. Retain the last full-page cursor so
        // later events reread only the tail, not the entire pending backlog.
        while (active()) {
          const fresh = isBaseline ? [] : newNotificationInteractions(seen, page.items, threads, user.id, since)
          if (isBaseline) since = Math.max(since, ...page.items.map(item => item.createdAt))
          // A rolling tail can turn over indefinitely without filling a page.
          seen = new Set(page.items.map(interactionIdentity))
          for (const { item, thread } of fresh) {
            if (!active()) return
            await showBrowserNotification(user.id, interactionIdentity(item), thread.name,
              item.type === 'APPROVAL' ? `${t('settings.notifications.approval')}: ${item.toolName}` : t('settings.notifications.question'),
              () => { void navigate(`/spaces/${encodeURIComponent(thread.chatSpaceId)}?thread=${encodeURIComponent(thread.threadId)}`) }, active)
          }
          if (!active()) return
          if (!page.nextCursor || page.nextCursor === cursor) break
          cursor = page.nextCursor
          seen.clear()
          page = await interactionService.listInteractions(null, cursor, 100)
        }
        if (active()) interactionsBaselineReady = true
      }).catch(error => {
        if (epoch === interactionsGen) invalidateInteractions()
        console.error('Browser notification refresh failed', error)
      })
    }
    const resetInteractions = () => {
      invalidateInteractions()
      pendingThreads = null
      if (enabled()) readInteractions(true)
    }
    const resetExecutions = () => {
      invalidateExecutions()
      pendingThreads = null
      if (enabled()) readExecutions(true)
    }
    const onPreferenceChanged = () => {
      if (disconnected || !enabled()) {
        invalidateAll()
        return
      }
      resetInteractions()
      resetExecutions()
    }
    window.addEventListener('notification-preference-changed', onPreferenceChanged)
    const storage = (event: StorageEvent) => {
      if (event.key === notificationStorageKey(user.id) || event.key === null) onPreferenceChanged()
    }
    window.addEventListener('storage', storage)
    const connection = events.subscribeConnectionState(state => {
      disconnected = state.status !== 'ready'
      if (disconnected) invalidateAll()
    })
    const dispose = events.subscribe({ kind: 'interactions' }, {
      onSubscribed: () => { disconnected = false; resetInteractions() },
      onResync: resetInteractions,
      onError: () => {
        pendingThreads = null
        invalidateInteractions()
      },
      onEvent: name => { if (name === 'changed') readInteractions() },
    })
    const disposeExecutions = events.subscribe({ kind: 'actor-threads' }, {
      onSubscribed: () => { disconnected = false; resetExecutions() },
      onResync: resetExecutions,
      onError: invalidateAll,
      onEvent: name => { if (name === 'changed') readExecutions() },
    })
    return () => {
      invalidateAll()
      connection(); dispose(); disposeExecutions()
      window.removeEventListener('notification-preference-changed', onPreferenceChanged)
      window.removeEventListener('storage', storage)
    }
  }, [user, expired, events, navigate])
  return null
}
