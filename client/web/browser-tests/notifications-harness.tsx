import { createRoot } from 'react-dom/client'
import { NotificationPreference } from '@/app/NotificationPreference'
import { AccountContext } from '@/features/account/account-context'
import { showBrowserNotification } from '@/shared/lib/browser-notifications'
import '@/styles.css'
import '@/features/settings/settings.css'

createRoot(document.getElementById('root')!).render(
  <AccountContext.Provider value={{ user: { id: 'fixture', username: 'fixture', role: 'USER' }, refresh: async () => {}, signOut: async () => {} }}>
    <NotificationPreference />
    <button onClick={() => { void showBrowserNotification('fixture', 'approval-1', 'Fixture conversation', '等待审批: read', () => { window.location.hash = 'conversation' }) }}>触发审批</button>
  </AccountContext.Provider>,
)
