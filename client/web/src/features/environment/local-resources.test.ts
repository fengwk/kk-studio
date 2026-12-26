import { afterEach, describe, expect, it, vi } from 'vitest'
import { request } from '@/shared/api/client'
import {
  environmentResourceQueryKeys,
  getLocalRuntimeInventory,
  listInstalledSkills,
  listLocalRuntimes,
  syncInstalledSkills,
  type LocalRuntime,
} from '@/features/environment/local-resources'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const execute = vi.mocked(request)

function respond(value: unknown) {
  execute.mockResolvedValue(value as never)
}

afterEach(() => execute.mockReset())

describe('environment local resource API helpers', () => {
  it('reads and syncs installed skills through their own endpoints', async () => {
    const installed = [{ id: 'skill', name: 'review', sha256: 'abc' }]
    respond(installed)
    const controller = new AbortController()

    await expect(listInstalledSkills('env/a', controller.signal)).resolves.toEqual(installed)
    expect(execute).toHaveBeenLastCalledWith(
      'GET /api/platform/environments/{environmentId}/installed-skills',
      { path: { environmentId: 'env/a' } },
      expect.objectContaining({ signal: controller.signal, timeoutMs: 75_000 }),
    )
    await expect(syncInstalledSkills('env/a')).resolves.toEqual(installed)
    expect(execute).toHaveBeenLastCalledWith(
      'POST /api/platform/environments/{environmentId}/sync-skills',
      { path: { environmentId: 'env/a' } },
      expect.objectContaining({ timeoutMs: 225_000 }),
    )
  })

  it('lists host runtimes from the environment local-runtimes endpoint', async () => {
    const runtimes: LocalRuntime[] = [
      {
        runtime: 'claude',
        version: '1.2.3',
        installed: true,
        supported: true,
        nativeAgent: true,
        probeFailed: false,
      },
    ]
    respond(runtimes)
    const controller = new AbortController()

    await expect(listLocalRuntimes('env/a', controller.signal)).resolves.toEqual(runtimes)
    expect(execute).toHaveBeenCalledWith(
      'GET /api/platform/environments/{environmentId}/local-runtimes',
      expect.objectContaining({
        path: { environmentId: 'env/a' },
      }),
      expect.objectContaining({ timeoutMs: 30_000, signal: controller.signal }),
    )
  })

  it('queries explicit runtime inventory by absolute cwd and kind', async () => {
    const inventory = {
      status: 'ok',
      partial: true,
      items: [{ name: 'gpt-5', description: 'Primary model' }],
    }
    respond(inventory)
    const controller = new AbortController()

    await expect(
      getLocalRuntimeInventory(
        'env/a',
        'claude/code',
        { cwd: '/work/project', kind: 'models' },
        controller.signal,
      ),
    ).resolves.toEqual(inventory)
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/local-runtimes/{runtime}/inventory',
      expect.objectContaining({
        path: { environmentId: 'env/a', runtime: 'claude/code' },
        body: { cwd: '/work/project', kind: 'models' },
      }),
      expect.objectContaining({ timeoutMs: 60_000, signal: controller.signal }),
    )
  })

  it('exposes stable environment resource query keys', () => {
    expect(environmentResourceQueryKeys.installedSkills('env-1')).toEqual([
      'environments',
      'installed-skills',
      'env-1',
    ])
    expect(environmentResourceQueryKeys.localRuntimes('env-1')).toEqual([
      'environments',
      'local-runtimes',
      'env-1',
    ])
  })
})
