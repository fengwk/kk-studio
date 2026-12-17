import { createRoot } from 'react-dom/client'
import { AppProviders } from '@/app/providers'
import { MemoryRouter, Route, Routes } from 'react-router'
import { ChatSpaceRoute } from '@/app/ChatSpaceRoute'
import { SettingsRoute } from '@/app/SettingsRoute'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

setLocale(new URLSearchParams(location.search).get('locale') === 'zh-CN' ? 'zh-CN' : 'en-US')
const spaceId = new URLSearchParams(location.search).get('space')

createRoot(document.getElementById('root')!).render(
  <AppProviders>
    {spaceId && <MemoryRouter initialEntries={[`/spaces/${spaceId}`]}>
      <Routes>
        <Route path="/" element={<ChatSpaceRoute />} />
        <Route path="/spaces/:spaceId" element={<ChatSpaceRoute />} />
        <Route path="/settings/:section" element={<SettingsRoute />} />
      </Routes>
    </MemoryRouter>}
  </AppProviders>,
)
