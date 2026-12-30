import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { systemSettingsService } from './system-settings-service'
import { useSystemSettingsEditor } from './useSystemSettingsEditor'

afterEach(() => vi.restoreAllMocks())

it.each(['2147483648', '9007199254740993'])('rejects retry count %s before PUT', async (value) => {
  const client = new QueryClient()
  vi.spyOn(systemSettingsService, 'get').mockResolvedValue(makeSettingsDto())
  vi.spyOn(systemSettingsService, 'getSchema').mockResolvedValue(makeSettingsSchema())
  const update = vi.spyOn(systemSettingsService, 'update').mockResolvedValue(makeSettingsDto())
  const { result } = renderHook(() => useSystemSettingsEditor(), {
    wrapper: ({ children }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  })
  await waitFor(() => expect(result.current.schema).not.toBeNull())
  const draft = structuredClone(result.current.draft!)
  draft.aiRuntime.retryMaxRetries = value
  act(() => result.current.updateDraft(draft))
  await act(() => result.current.save())
  expect(update).not.toHaveBeenCalled()
  expect(result.current.draftError).not.toBeNull()
  expect(result.current.draft?.aiRuntime.retryMaxRetries).toBe(value)
})
