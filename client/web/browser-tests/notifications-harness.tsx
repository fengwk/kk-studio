import '@/test-support/deployment-fixture'
import type { HarnessActorThreadDTO } from '@/shared/api/generated/contracts'
import { createRoot } from 'react-dom/client'
import { NotificationPreference } from '@/app/NotificationPreference'
import { AccountContext } from '@/features/account/account-context'
import { newExecutionNotifications, showBrowserNotification } from '@/app/browser-notifications'
import '@/styles.css'
import '@/features/settings/settings.css'

createRoot(document.getElementById('root')!).render(
  <AccountContext.Provider value={{ user: { id: '1', username: 'fixture', role: 'USER' }, refresh: async () => {}, signOut: async () => {} }}>
    <NotificationPreference />
    {(['COMPLETED', 'FAILED'] as const).map(outcome => <button key={outcome} onClick={() => {
      const rows = newExecutionNotifications(new Map([['2', { lastKnownEndEntryId: null, ownRunObserved: true }]]), [{ threadId: '2', name: 'Fixture conversation', status: 'IDLE', lastExecution: { turnStartEntryId: outcome === 'COMPLETED' ? '3' : '5', endEntryId: outcome === 'COMPLETED' ? '4' : '6', outcome, endedAt: 1 } } as HarnessActorThreadDTO], '1').notify
      for (const row of rows) void showBrowserNotification('1', `execution:${row.lastExecution!.endEntryId}`, row.name, outcome === 'FAILED' ? '执行失败' : '执行完成', () => { window.location.hash = outcome })
    }}>{outcome}</button>)}
    <button onClick={() => { void showBrowserNotification('1', 'invocation:7', 'Fixture conversation', '等待审批: read', () => { window.location.hash = 'conversation' }) }}>触发审批</button>
  </AccountContext.Provider>,
)
