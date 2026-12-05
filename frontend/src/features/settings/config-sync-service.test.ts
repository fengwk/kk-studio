import { afterEach, describe, expect, it, vi } from 'vitest'
import { request } from '@/shared/api/client'
import { configSyncService } from '@/features/settings/config-sync-service'
import type {
  ConfigSyncImportCheckDTO,
  ConfigSyncImportResultDTO,
  ConfigSyncInventoryDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const apiRequest = vi.mocked(request)

describe('configSyncService', () => {
  afterEach(() => apiRequest.mockReset())

  it('uses the current-user inventory and export endpoints', async () => {
    const inventory: ConfigSyncInventoryDTO = {
      items: [{ kind: 'agents', name: 'reviewer', dependencies: [{ kind: 'providers', name: 'openai' }] }],
    }
    apiRequest.mockResolvedValue(inventory)

    await expect(configSyncService.getInventory()).resolves.toBe(inventory)
    expect(apiRequest).toHaveBeenCalledWith('GET /api/me/config-sync', {})

    const items = [{ kind: 'providers' as const, name: 'openai' }]
    apiRequest.mockResolvedValue({ yaml: 'providers: []' })
    await expect(configSyncService.exportConfig(items)).resolves.toEqual({ yaml: 'providers: []' })
    expect(apiRequest).toHaveBeenCalledWith('POST /api/me/config-sync/export', { body: { items } })
  })

  it('prechecks a new personal configuration file on the current-user endpoint', async () => {
    const response: ConfigSyncImportCheckDTO = {
      created: [{ kind: 'providers', name: 'openai' }],
      conflicts: [{ kind: 'models', name: 'openai/gpt' }],
      skipped: [{ kind: 'agents', name: 'broken', reason: 'unsupported tool' }],
      credentialsRequired: [{ kind: 'providers', name: 'openai' }],
    }
    apiRequest.mockResolvedValue(response)

    await expect(configSyncService.checkImport('providers: []')).resolves.toBe(response)
    expect(apiRequest).toHaveBeenCalledWith('POST /api/me/config-sync/check-import', {
      body: { yaml: 'providers: []' },
    })
  })

  it('sends explicit keep-existing conflict acknowledgements and partial-import consent', async () => {
    const response: ConfigSyncImportResultDTO = {
      imported: [{ kind: 'providers', name: 'openai' }],
      skipped: [],
      credentialsRequired: [{ kind: 'providers', name: 'openai' }],
    }
    const conflicts = [{ kind: 'models' as const, name: 'openai/gpt' }]
    apiRequest.mockResolvedValue(response)

    await expect(configSyncService.importConfig('providers: []')).resolves.toBe(response)
    expect(apiRequest).toHaveBeenCalledWith('POST /api/me/config-sync/import', {
      body: { yaml: 'providers: []', allowPartial: false, keepExisting: false, confirmedConflicts: [] },
    })

    apiRequest.mockClear()
    await expect(configSyncService.importConfig('providers: []', true, true, conflicts)).resolves.toBe(response)
    expect(apiRequest).toHaveBeenCalledWith('POST /api/me/config-sync/import', {
      body: { yaml: 'providers: []', allowPartial: true, keepExisting: true, confirmedConflicts: conflicts },
    })
  })
})
