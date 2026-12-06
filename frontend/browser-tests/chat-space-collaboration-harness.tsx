import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter, Route, Routes } from 'react-router'
import { ChatSpaceRoute } from '@/app/ChatSpaceRoute'
import { AccountProvider } from '@/features/account/AccountProvider'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

setLocale('en-US')
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
const spaceId = new URLSearchParams(location.search).get('space')

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={queryClient}>
    {spaceId && <MemoryRouter initialEntries={[`/spaces/${spaceId}`]}>
      <AccountProvider>
        <Routes>
          <Route path="/" element={<ChatSpaceRoute />} />
          <Route path="/spaces/:spaceId" element={<ChatSpaceRoute />} />
        </Routes>
      </AccountProvider>
    </MemoryRouter>}
  </QueryClientProvider>,
)
