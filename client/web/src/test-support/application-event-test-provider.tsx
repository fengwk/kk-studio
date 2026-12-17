import { useState, type PropsWithChildren } from 'react'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

/** Supplies the real application-event manager while keeping tests off the network. */
export function ApplicationEventTestProvider({ children }: PropsWithChildren) {
  const [sockets] = useState(() => new FakeApplicationEventChannelHarness())
  return (
    <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
      {children}
    </ApplicationEventProvider>
  )
}
