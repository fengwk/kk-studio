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
    const claim = `${key(userId)}:event:${eventId}`
    try {
      if (localStorage.getItem(claim)) return
      localStorage.setItem(claim, 'true')
    } catch { return }
    const notification = new Notification(title, { body, tag: claim })
    notification.onclick = () => { notification.close(); window.focus(); open() }
  })
}
