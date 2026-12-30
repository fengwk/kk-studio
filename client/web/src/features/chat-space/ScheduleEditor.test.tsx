import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { expect, it, vi } from 'vitest'
import type { ChatSpaceScheduleDraftDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { ScheduleEditor } from './ScheduleEditor'
import { repeatTrigger } from './schedule-trigger'

it('pins a Local Agent to its bound Environment for new sessions and disables cross-Environment Agents for branches', async () => {
  setLocale('en-US')
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  function Harness() {
    const [draft, setDraft] = useState<ChatSpaceScheduleDraftDTO>({
      title: 'Check', message: 'Run', enabled: true, agentId: 'local', timeZone: 'UTC',
      target: { type: 'NEW_SESSION', environmentId: 'other', workspaceMode: 'EXISTING', cwd: '/old' },
      trigger: repeatTrigger('DAILY', 0),
    })
    return <ScheduleEditor spaceId="room" spaces={[{ value: 'room', label: 'Team' }]} draft={draft} edit loading={false} unavailable={false} busy={false} error=""
      agents={{
        status: 'success',
        options: [{ value: 'local', label: 'Local Agent' }, { value: 'builtin', label: 'Builtin Agent' }],
        environmentByAgent: new Map<string, string | null>([['local', 'host'], ['builtin', null]]),
      }}
      environments={{ status: 'success', options: [{ value: 'host', label: 'Host' }, { value: 'other', label: 'Other' }] }}
      groups={[]} threads={[{ value: 'thread', label: 'Thread A' }]}
      threadEnvironments={new Map([['thread', 'other']])}
      onChange={patch => setDraft(current => ({ ...current, ...patch }))} onCancel={() => {}} onSave={() => {}} />
  }
  render(<MemoryRouter><QueryClientProvider client={client}><Harness /></QueryClientProvider></MemoryRouter>)
  const choose = async (field: string, option: string) => {
    fireEvent.click(screen.getByRole('button', { name: field }))
    fireEvent.click(await screen.findByRole('option', { name: option }))
  }

  await waitFor(() => expect(screen.getByRole('button', { name: 'Environment' })).toHaveTextContent('Host'))
  expect(screen.getByRole('button', { name: 'Environment' })).toBeDisabled()
  expect(screen.getByRole('combobox', { name: 'Working directory' })).toHaveValue('')

  await choose('Target', 'Branch thread')
  await choose('Source thread', 'Thread A')
  await choose('Agent', 'Builtin Agent')
  fireEvent.click(screen.getByRole('button', { name: 'Agent' }))
  expect(screen.getByRole('option', { name: 'Local Agent' })).toBeDisabled()
  expect(screen.getByRole('option', { name: 'Builtin Agent' })).toBeEnabled()
})

it('drops the old placement and timing fields when changing the target and trigger', async () => {
  setLocale('en-US')
  const save = vi.fn()
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  function Harness() {
    const [draft, setDraft] = useState<ChatSpaceScheduleDraftDTO>({
      title: 'Check', message: 'Run', enabled: true, agentId: 'agent', timeZone: 'UTC',
      target: { type: 'NEW_SESSION', environmentId: 'host', workspaceMode: 'EXISTING', cwd: '/work', groupId: 'folder' },
      trigger: repeatTrigger('WEEKLY', 0),
    })
    return <ScheduleEditor spaceId="room" spaces={[{ value: 'room', label: 'Team' }]} draft={draft} edit loading={false} unavailable={false} busy={false} error=""
      agents={{ status: 'success', options: [{ value: 'agent', label: 'Agent A' }] }}
      environments={{ status: 'success', options: [{ value: 'host', label: 'Host' }] }}
      groups={[{ value: 'folder', label: 'Folder' }]} threads={[{ value: 'thread', label: 'Thread A' }]}
      onChange={patch => setDraft(current => ({ ...current, ...patch }))} onCancel={() => {}} onSave={() => save(draft)} />
  }
  render(<MemoryRouter><QueryClientProvider client={client}><Harness /></QueryClientProvider></MemoryRouter>)
  const choose = async (field: string, option: string) => {
    fireEvent.click(screen.getByRole('button', { name: field }))
    fireEvent.click(await screen.findByRole('option', { name: option }))
  }

  const directory = screen.getByRole('combobox', { name: 'Working directory' })
  expect(directory).toBeRequired()
  expect(directory).toHaveValue('/work')
  await choose('Target', 'Branch thread')
  expect(screen.queryByRole('combobox', { name: 'Working directory' })).not.toBeInTheDocument()
  await choose('Source thread', 'Thread A')
  await choose('Frequency', 'Hourly')
  fireEvent.change(screen.getByLabelText('Minute (0–59)'), { target: { value: '27' } })
  fireEvent.click(screen.getByRole('button', { name: 'Save' }))
  expect(save.mock.lastCall?.[0].trigger).toEqual({ type: 'REPEAT', frequency: 'HOURLY', minute: 27, catchUpMinutes: 0 })

  await choose('Frequency', 'Cron')
  fireEvent.change(screen.getByLabelText('5-field cron'), { target: { value: '15 8 * * *' } })
  fireEvent.change(screen.getByLabelText('Time zone'), { target: { value: 'Asia/Shanghai' } })
  fireEvent.click(screen.getByRole('button', { name: 'Save' }))
  expect(save.mock.lastCall?.[0]).toEqual({
    title: 'Check', message: 'Run', enabled: true, agentId: 'agent', timeZone: 'Asia/Shanghai',
    target: { type: 'BRANCH', spaceId: 'room', threadId: 'thread' },
    trigger: { type: 'REPEAT', frequency: 'CRON', cron: '15 8 * * *', catchUpMinutes: 0 },
  })
})
