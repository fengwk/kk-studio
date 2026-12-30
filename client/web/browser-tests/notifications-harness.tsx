import '@/test-support/deployment-fixture'
import type { HarnessActorThreadDTO } from '@/shared/api/generated/contracts'
import { createRoot } from 'react-dom/client'
import { NotificationPreference } from '@/app/NotificationPreference'
import { AccountContext } from '@/features/account/account-context'
import { newExecutionNotifications, showBrowserNotification } from '@/app/browser-notifications'
import '@/styles.css'
import '@/features/settings/settings.css'

createRoot(document.getElementById('root')!).render(
  <AccountContext.Provider value={{ user: { id: 'fixture', username: 'fixture', role: 'USER' }, refresh: async () => {}, signOut: async () => {} }}>
    <NotificationPreference />
    {(['COMPLETED', 'FAILED'] as const).map(outcome => <button key={outcome} onClick={() => {
      const rows = newExecutionNotifications(new Map([['root', { lastKnownEndEntryId: null, ownRunObserved: true }]]), [{ threadId: 'root', name: 'Fixture conversation', status: 'IDLE', lastExecution: { turnStartEntryId: 'turn-start', endEntryId: outcome, outcome, endedAt: 1 } } as HarnessActorThreadDTO], 'fixture').notify
      for (const row of rows) void showBrowserNotification('fixture', `execution:${row.lastExecution!.endEntryId}`, row.name, outcome === 'FAILED' ? '执行失败' : '执行完成', () => { window.location.hash = outcome })
    }}>{outcome}</button>)}
    <button onClick={() => { void showBrowserNotification('fixture', 'approval-1', 'Fixture conversation', '等待审批: read', () => { window.location.hash = 'conversation' }) }}>触发审批</button>
  </AccountContext.Provider>,
)
