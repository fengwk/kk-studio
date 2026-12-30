import type { HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { isAcceptingExecutionInput } from '@/shared/lib/thread-execution-status'
import { interactionIdentity } from '@/shared/lib/interactions'
import { scopedStorageKey } from '@/shared/deployment-scope'

export const notificationStorageKey = (userId: string) => scopedStorageKey(`notifications:${userId}`)
export function notificationEnabled(userId: string): boolean {
  try { return localStorage.getItem(notificationStorageKey(userId)) === 'true' } catch { return false }
}
export function setNotificationEnabled(userId: string, enabled: boolean): boolean {
  try {
    localStorage.setItem(notificationStorageKey(userId), String(enabled))
    window.dispatchEvent(new Event('notification-preference-changed'))
    return enabled
  } catch { return false }
}
export function notificationSupport(): 'unsupported' | NotificationPermission {
  return typeof Notification === 'undefined' || !navigator.locks ? 'unsupported' : Notification.permission
}

interface ExecutionObservation {
  lastKnownEndEntryId: string | null
  ownRunObserved: boolean
}

/** Missing rows establish a baseline; null end facts preserve the last known identity. */
export function newExecutionNotifications(
  previous: ReadonlyMap<string, ExecutionObservation>, threads: HarnessActorThreadDTO[], userId: string,
): { next: Map<string, ExecutionObservation>; notify: HarnessActorThreadDTO[] } {
  const next = new Map<string, ExecutionObservation>()
  const notify: HarnessActorThreadDTO[] = []
  for (const thread of threads) {
    const before = previous.get(thread.threadId)
    const last = thread.status === 'IDLE' ? thread.lastExecution : null
    if (last != null) {
      if (last.endEntryId !== before?.lastKnownEndEntryId
        && (before?.lastKnownEndEntryId != null || before?.ownRunObserved)
        && (last.outcome === 'COMPLETED' || last.outcome === 'FAILED')) notify.push(thread)
      next.set(thread.threadId, { lastKnownEndEntryId: last.endEntryId, ownRunObserved: false })
    } else {
      next.set(thread.threadId, {
        lastKnownEndEntryId: before?.lastKnownEndEntryId ?? null,
        ownRunObserved: thread.status !== 'IDLE'
          && (before?.ownRunObserved === true || (isAcceptingExecutionInput(thread.status) && thread.currentActorId === userId)),
      })
    }
  }
  return { next, notify }
}

/** Only fresh, root-thread human interactions with a confirmed current actor qualify. */
export function newNotificationInteractions(
  previous: ReadonlySet<string>, items: InteractionDTO[], threads: HarnessActorThreadDTO[], userId: string, since: number,
): { item: Exclude<InteractionDTO, { type: 'ENVIRONMENT_WAIT' }>; thread: HarnessActorThreadDTO }[] {
  return items.flatMap(item => {
    if (item.type === 'ENVIRONMENT_WAIT' || item.threadId !== item.rootThreadId || item.createdAt <= since
      || previous.has(interactionIdentity(item)) || (item.type === 'LOCAL_QUESTION' && item.answerStatus !== 'UNANSWERED')) return []
    const thread = threads.find(thread => thread.threadId === item.threadId && thread.currentActorId === userId)
    return thread ? [{ item, thread }] : []
  })
}

/** The lock serializes the persistent claim; unavailable storage means no notification. */
export async function showBrowserNotification(userId: string, eventId: string, title: string, body: string, open: () => void): Promise<void> {
  if (!notificationEnabled(userId) || notificationSupport() !== 'granted' || (!document.hidden && document.hasFocus())) return
  await navigator.locks.request(notificationStorageKey(userId), () => {
    if (!notificationEnabled(userId) || notificationSupport() !== 'granted' || (!document.hidden && document.hasFocus())) return
    const claim = `${notificationStorageKey(userId)}:events`
    try {
      let recent: string[] = []
      const raw = localStorage.getItem(claim)
      if (raw) {
        try {
          const value: unknown = JSON.parse(raw)
          if (Array.isArray(value) && value.every(id => typeof id === 'string')) recent = value
        } catch { /* Damaged claims are treated as empty. */ }
      }
      if (recent.includes(eventId)) return
      localStorage.setItem(claim, JSON.stringify([...recent.slice(-199), eventId]))
    } catch { return }
    const notification = new Notification(title, { body, tag: `${notificationStorageKey(userId)}:${eventId}` })
    notification.onclick = () => { notification.close(); window.focus(); open() }
  })
}
