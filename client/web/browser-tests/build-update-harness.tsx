import { createRoot } from 'react-dom/client'
import { useEffect, useState } from 'react'
import { ApplicationEventProvider } from '@/platform/app-events/context'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import { BuildUpdateNotice } from '@/app/BuildUpdateNotice'
import { FakeApplicationEventChannel } from '@/test-support/fake-event-channel'
import { setLocale } from '@/shared/i18n'
import '@/styles.css'

declare global {
  interface Window {
    __buildConnectionUrls: string[]
    __forceBuildMismatch: () => void
    __toggleBuildEvents: () => void
    __buildChannelCount: () => number
    __buildEventsEnabled: boolean
  }
}

setLocale('en-US')
const channels: FakeApplicationEventChannel[] = []
window.__buildConnectionUrls = []

const channelFactory: ApplicationEventChannelFactory = (url, handlers) => {
  window.__buildConnectionUrls.push(url)
  const channel = new FakeApplicationEventChannel(url, handlers)
  channels.push(channel)
  return channel
}

export function BuildUpdateHarness() {
  const [enabled, setEnabled] = useState(true)
  useEffect(() => {
    window.__forceBuildMismatch = () => channels.at(-1)?.closeWith(4000, 'STUDIO_VERSION_CHANGED')
    window.__toggleBuildEvents = () => setEnabled((current) => !current)
    window.__buildChannelCount = () => channels.length
    window.__buildEventsEnabled = enabled
  }, [enabled])

  return (
    <ApplicationEventProvider enabled={enabled} channelFactory={channelFactory}>
      <BuildUpdateNotice />
    </ApplicationEventProvider>
  )
}

const root = document.getElementById('root')
if (root) {
  createRoot(root).render(<BuildUpdateHarness />)
}
