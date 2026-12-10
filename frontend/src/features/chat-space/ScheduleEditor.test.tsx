import { useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { expect, it, vi } from 'vitest'
import type { ChatSpaceScheduleDraftDTO } from '@/shared/api/generated/contracts'
import { setLocale } from '@/shared/i18n'
import { ScheduleEditor } from './ScheduleEditor'
import { repeatTrigger } from './schedule-trigger'

it('drops the old placement and timing fields when changing the target and trigger', async () => {
  setLocale('en-US')
  const save = vi.fn()
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  function Harness() {
    const [draft, setDraft] = useState<ChatSpaceScheduleDraftDTO>({
      title: 'Check', message: 'Run', enabled: true, agentId: 'agent', timeZone: 'UTC',
      target: { type: 'NEW_SESSION', environmentId: 'host', cwd: '/work', groupId: 'folder' },
      trigger: repeatTrigger('WEEKLY', 0),
    })
    return <ScheduleEditor spaceId="room" draft={draft} edit loading={false} unavailable={false} busy={false} error=""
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
  await choose('Source branch', 'Thread A')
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
    target: { type: 'BRANCH', threadId: 'thread' },
    trigger: { type: 'REPEAT', frequency: 'CRON', cron: '15 8 * * *', catchUpMinutes: 0 },
  })
})
