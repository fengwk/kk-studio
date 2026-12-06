import { lazy, Suspense } from 'react'
import { Route, Routes } from 'react-router'
import { useI18n } from '@/shared/i18n'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'

const SettingsRoute = lazy(async () => ({ default: (await import('@/app/SettingsRoute')).SettingsRoute }))
const ChatSpaceRoute = lazy(async () => ({ default: (await import('@/app/ChatSpaceRoute')).ChatSpaceRoute }))

export function AppRouter() {
  const { t } = useI18n()
  return <Routes>
    <Route path="/settings/:section" element={<Suspense fallback={<StateBlock title={t('settings.loading')} />}><SettingsRoute /></Suspense>} />
    <Route path="/" element={<Suspense fallback={<StateBlock title={t('chatSpace.loading')} />}><ChatSpaceRoute /></Suspense>} />
    <Route path="/spaces/:spaceId" element={<Suspense fallback={<StateBlock title={t('chatSpace.loading')} />}><ChatSpaceRoute /></Suspense>} />
    <Route path="*" element={<StateBlock title={t('chatSpace.unavailable')} tone="danger" />} />
  </Routes>
}
