import { useId, useState } from 'react'
import { formatAgentLabel } from '@/shared/lib/agent-label'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { matchPath, parsePath, useLocation } from 'react-router'
import { useAccount } from '@/features/account/account-context'
import { listChatSpaceAgents, listChatSpaces, shareChatSpaceAgent, unshareChatSpaceAgent } from '@/features/chat-space/chat-space-api'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { useAgentSharingSkills } from '@/features/chat-space/useAgentSharingSkills'
import { isConflictReason } from '@/shared/api/client'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/platform/app-events/useResourceSync'
import { useI18n } from '@/shared/i18n'
import { queryKeys } from '@/shared/lib/query-keys'
import { toUserFacingErrorMessage } from '@/shared/lib/user-facing-error'
import { Button } from '@/shared/ui/controls/Button'
import { FieldError } from '@/shared/ui/controls/FieldError'
import { Select } from '@/shared/ui/controls/Select'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { Dialog } from '@/shared/ui/overlays/Dialog'

/** Only personal Agent cards open this dialog; the destination must be a current membership. */
export function AgentSpaceSharingDialog({ agent, environmentName, onClose }: {
  agent: Pick<AgentDTO, 'id' | 'name' | 'driver'>; environmentName?: string | null; onClose: () => void
}) {
  const { t } = useI18n()
  const { user } = useAccount()
  const client = useQueryClient()
  const from = useLocation().state?.from
  const [selected, setSelected] = useState(() =>
    typeof from === 'string' ? matchPath('/spaces/:spaceId', parsePath(from).pathname ?? '')?.params.spaceId ?? '' : '')
  const labelId = useId()
  const promptId = useId()
  const userId = user!.id
  const spacesKey = chatSpaceKeys.spaces(userId)
  const spaces = useQuery({ queryKey: spacesKey, queryFn: ({ signal }) => listChatSpaces(signal) })
  const space = spaces.data?.find(item => item.id === selected)
  const sharing = useQuery({ queryKey: chatSpaceKeys.agents(selected), enabled: !!space,
    queryFn: ({ signal }) => listChatSpaceAgents(selected, signal) })
  useResourceSync({ kind: 'chat-spaces' }, {
    sync: () => client.invalidateQueries({ queryKey: spacesKey }), syncOn: name => name === 'changed',
  })
  useResourceSync(space ? { kind: 'chat-space', id: space.id } : null, {
    sync: () => client.invalidateQueries({ queryKey: chatSpaceKeys.agents(selected) }), syncOn: name => name === 'changed',
  })
  const shared = Boolean(sharing.data?.some(item => item.id === agent.id && item.sharedInSpace))
  const skills = useAgentSharingSkills(agent.id)
  const write = useMutation({
    mutationFn: ({ id, remove }: { id: string; remove: boolean }) =>
      remove ? unshareChatSpaceAgent(id, agent.id) : shareChatSpaceAgent(id, agent.id),
    onSuccess: async (_, { id }) => {
      await Promise.all([
        client.invalidateQueries({ queryKey: chatSpaceKeys.agents(id) }),
        client.invalidateQueries({ queryKey: queryKeys.agents.list }),
        client.invalidateQueries({ queryKey: ['thread-agent-identities', userId] }),
      ])
      onClose()
    },
  })
  const unavailable = !space || !spaces.isSuccess || !sharing.isSuccess || spaces.isFetching || sharing.isFetching
    || (!shared && !skills.ready)
  const retry = spaces.isError ? () => void spaces.refetch()
    : space && sharing.isError ? () => void sharing.refetch()
      : !shared && skills.failed ? skills.retry : undefined
  return <Dialog role="alertdialog" title={t('chatSpace.agentSharingTitle', { name: formatAgentLabel(agent.name, environmentName) })} ariaDescribedBy={promptId}
    initialFocusSelector="[data-autofocus]" pending={write.isPending} onClose={onClose}>
    <div className="modal-body">
      <div className="form-group">
        <label htmlFor={labelId}>{t('chatSpace.sharingSpace')}</label>
        <Select id={labelId} aria-label={t('chatSpace.sharingSpace')} value={space?.id ?? ''}
          options={(spaces.data ?? []).map(item => ({ value: item.id, label: item.title }))}
          disabled={!spaces.isSuccess || write.isPending} onChange={id => { write.reset(); setSelected(id) }} />
      </div>
      <div id={promptId}>
        <p>{t(shared ? 'chatSpace.shared' : agent.driver === 'local' ? 'chatSpace.shareLocalAgentPrompt' : 'chatSpace.shareBuiltinAgentPrompt')}</p>
        {!shared && skills.installsSkills && <p>{t('chatSpace.shareAgentSkillsPrompt')}</p>}
      </div>
      {retry && <StateBlock tone="danger" title={t('shared.requestFailed')}
        action={<Button variant="secondary" size="compact" onClick={retry}>{t('shared.retry')}</Button>} />}
      {write.isError && <FieldError role="alert">{isConflictReason(write.error, 'ASSET_UNAVAILABLE')
        ? t('chatSpace.unavailable') : toUserFacingErrorMessage(write.error)}</FieldError>}
    </div>
    <div className="modal-footer">
      <Button variant="secondary" data-autofocus onClick={onClose} disabled={write.isPending}>{t('shared.cancel')}</Button>
      <Button loading={write.isPending} disabled={unavailable} onClick={() => { if (space) write.mutate({ id: space.id, remove: shared }) }}>
        {t(shared ? 'chatSpace.unshare' : 'chatSpace.share')}
      </Button>
    </div>
  </Dialog>
}
