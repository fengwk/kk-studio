import { createRoot } from 'react-dom/client'
import { MemoryRouter, Route, Routes } from 'react-router'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { SettingsRoute } from '@/app/SettingsRoute'
import { AccountContext } from '@/features/account/account-context'
import { applicationContributions } from '@/app/application-contributions'
import { ApplicationContributionsProvider } from '@/platform/extensions/ApplicationContributionsContext'
import { ApplicationEventProvider } from '@/platform/app-events'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

const params = new URLSearchParams(window.location.search)
setLocale(params.get('locale') === 'en-US' ? 'en-US' : 'zh-CN')

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
    <ApplicationContributionsProvider contributions={applicationContributions}><ApplicationEventProvider enabled={false}>
      <AccountContext.Provider value={{ user: { id: 'owner', username: 'owner', role: 'USER' }, refresh: async () => {}, signOut: async () => {} }}>
        <MemoryRouter initialEntries={[`/settings/${params.get('section') ?? 'skills'}`]}>
          <Routes><Route path="/settings/:section" element={<SettingsRoute />} /></Routes>
        </MemoryRouter>
      </AccountContext.Provider>
    </ApplicationEventProvider></ApplicationContributionsProvider>
  </QueryClientProvider>,
)
