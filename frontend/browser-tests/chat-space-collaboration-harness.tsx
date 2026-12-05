import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter, Route, Routes } from 'react-router'
import { WorkspaceRoute } from '@/app/WorkspaceRoute'
import { AccountProvider } from '@/features/account/AccountProvider'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

setLocale('en-US')
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
const workspace = new URLSearchParams(location.search).get('workspace')

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={queryClient}>
    {workspace && <MemoryRouter initialEntries={[`/workspaces/${workspace}`]}>
      <AccountProvider>
        <Routes>
          <Route path="/" element={<WorkspaceRoute />} />
          <Route path="/workspaces/:workspaceId" element={<WorkspaceRoute />} />
        </Routes>
      </AccountProvider>
    </MemoryRouter>}
  </QueryClientProvider>,
)
