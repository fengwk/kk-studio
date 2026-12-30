import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { SettingsToolbar } from './SettingsToolbar'
import { SystemSettingsSchemaRenderer } from './SystemSettingsSchemaRenderer'
import { systemSettingsService } from './system-settings-service'
import { useSystemSettingsEditor } from './useSystemSettingsEditor'

afterEach(() => vi.restoreAllMocks())

function RetryEditor() {
  const editor = useSystemSettingsEditor()
  if (!editor.schema || !editor.draft) return null
  const sections = editor.schema.sections.filter(section => section.key === 'aiRuntime')
  return <>
    <SettingsToolbar editor={editor} />
    <SystemSettingsSchemaRenderer schema={{ sections }} draft={editor.draft} onChange={editor.updateDraft} />
  </>
}

it.each(['2147483648', '9007199254740993'])('rejects typed retry count %s before PUT', async (value) => {
  const user = userEvent.setup()
  const client = new QueryClient()
  vi.spyOn(systemSettingsService, 'get').mockResolvedValue(makeSettingsDto())
  vi.spyOn(systemSettingsService, 'getSchema').mockResolvedValue(makeSettingsSchema())
  const update = vi.spyOn(systemSettingsService, 'update').mockResolvedValue(makeSettingsDto())
  render(<QueryClientProvider client={client}><RetryEditor /></QueryClientProvider>)
  const input = await screen.findByRole('textbox', { name: '最大重试次数' })
  await user.clear(input)
  await user.type(input, value)
  expect(input).toHaveValue(value)
  await user.click(screen.getByRole('button', { name: '保存' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('2147483647')
  expect(update).not.toHaveBeenCalled()
  expect(input).toHaveValue(value)
})
