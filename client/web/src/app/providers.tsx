import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import type { PropsWithChildren } from 'react'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import { applicationContributions } from '@/app/application-contributions'
import { AccountProvider } from '@/features/account/AccountProvider'
import { interactionDraftStore } from '@/features/thread/runtime/interactions/interaction-draft-store'
import { ApplicationContributionsProvider } from '@/platform/extensions/ApplicationContributionsContext'

const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false } },
})

const clearClientSessionDrafts = () => {
  interactionDraftStore.clear()
}

export function AppProviders({ children, channelFactory }: PropsWithChildren<{ channelFactory?: ApplicationEventChannelFactory }>) {
  return (
    <QueryClientProvider client={queryClient}>
      <ApplicationContributionsProvider contributions={applicationContributions}>
        <AccountProvider channelFactory={channelFactory} onClearSession={clearClientSessionDrafts}>{children}</AccountProvider>
      </ApplicationContributionsProvider>
    </QueryClientProvider>
  )
}
