import { BrowserNotifications } from './BrowserNotifications'
import { AppRouter } from '@/app/router'
import { BuildUpdateNotice } from '@/app/BuildUpdateNotice'

export default function App() {
  return (
    <>
      <BuildUpdateNotice />
      <BrowserNotifications />
      <AppRouter />
    </>
  )
}
