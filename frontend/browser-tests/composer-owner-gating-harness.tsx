import { useState } from 'react'
import { createRoot } from 'react-dom/client'
import { ThreadComposer } from '@/features/thread/runtime/thread-panel/ThreadComposer'
import { threadEnvironmentCapabilityState } from '@/features/thread/runtime/thread-environment-capabilities'
import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'
import type { ComposerPart } from '@/features/thread/composer/composer-parts'
import { setLocale, useI18n } from '@/shared/i18n'
import '@/features/thread/chat-space/thread-chat-space.css'
import '@/styles.css'

setLocale('en-US')

const ownerEnvironment: EnvironmentSummaryDTO = {
  id: 'owner-environment',
  name: 'Owner environment',
  status: 'READY',
  ready: true,
  capabilities: [{ name: 'file', enabled: false }, { name: 'local-agent', enabled: false }],
}
const attachmentsDisabled = threadEnvironmentCapabilityState(ownerEnvironment, 'file') === 'unavailable'
const localAgentSendBlocked = threadEnvironmentCapabilityState(ownerEnvironment, 'local-agent') === 'unavailable'

export function OwnerGatingHarness() {
  const { t } = useI18n()
  const [parts, setParts] = useState<ComposerPart[]>([])
  return <div style={{ height: '100dvh', display: 'flex', flexDirection: 'column', padding: 16 }}>
    <header style={{ padding: '12px 0', fontWeight: 600 }}>Owner environment · Local Agent</header>
    <div style={{ flex: 1 }} />
    {localAgentSendBlocked && <div className="thread-draft-notice" role="status">
      {t('ai.runtime.composer.localAgentUnavailable')}
    </div>}
    <ThreadComposer
      parts={parts}
      pending={false}
      disabled={false}
      sendDisabled={localAgentSendBlocked}
      attachmentsDisabled={attachmentsDisabled}
      onPartsChange={setParts}
      onSubmit={() => undefined}
      onCommand={() => undefined}
    />
  </div>
}

const rootElement = document.getElementById('root')
if (rootElement) {
  createRoot(rootElement).render(<OwnerGatingHarness />)
}
