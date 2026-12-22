import type { HarnessActorThreadDTO, InteractionDTO } from '@/shared/api/generated/contracts'
import { interactionIdentity } from './interactions'

const key = (userId: string) => `kk-studio:notifications:${userId}`
export function notificationEnabled(userId: string): boolean {
  try { return localStorage.getItem(key(userId)) === 'true' } catch { return false }
}
export function setNotificationEnabled(userId: string, enabled: boolean): boolean {
  try {
    localStorage.setItem(key(userId), String(enabled))
    window.dispatchEvent(new Event('notification-preference-changed'))
    return enabled
  } catch { return false }
}
export function notificationSupport(): 'unsupported' | NotificationPermission {
  return typeof Notification === 'undefined' || !navigator.locks ? 'unsupported' : Notification.permission
}

/** A known root must acquire a new terminal entry after the baseline. */
export function newExecutionNotifications(previous: ReadonlyMap<string, HarnessActorThreadDTO>, threads: HarnessActorThreadDTO[]): HarnessActorThreadDTO[] {
  return threads.filter(thread => {
    const last = thread.lastExecution
    const before = previous.get(thread.threadId)
    return before != null && last != null && before.lastExecution?.endEntryId !== last.endEntryId
      && last.endedAt > before.updatedAt
      && (last.outcome === 'COMPLETED' || last.outcome === 'FAILED')
  })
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
  await navigator.locks.request('kk-studio:notifications', () => {
    if (!notificationEnabled(userId) || notificationSupport() !== 'granted' || (!document.hidden && document.hasFocus())) return
    const claim = `${key(userId)}:events`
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
    const notification = new Notification(title, { body, tag: `${key(userId)}:${eventId}` })
    notification.onclick = () => { notification.close(); window.focus(); open() }
  })
}
