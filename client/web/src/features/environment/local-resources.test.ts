import { afterEach, describe, expect, it, vi } from 'vitest'
import { request } from '@/shared/api/client'
import {
  addEnvironmentSkills,
  checkEnvironmentSkills,
  discoverEnvironmentSkills,
  environmentResourceQueryKeys,
  getLocalRuntimeInventory,
  listEnvironmentSkills,
  listLocalRuntimes,
  removeEnvironmentSkill,
  updateEnvironmentSkill,
  type LocalRuntime,
  type SkillItem,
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
  it('lists environment skills through POST action list and forwards the abort signal', async () => {
    const items: SkillItem[] = [
      {
        name: 'review',
        description: 'Review changes',
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        path: 'skills/review',
        commit: 'abcdef1234567890',
        contentHash: 'sha256:1',
        status: 'installed',
      },
    ]
    respond({ items })
    const controller = new AbortController()

    await expect(listEnvironmentSkills('env/a', controller.signal)).resolves.toEqual(items)
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env/a' },
        body: { action: 'list' },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number), signal: controller.signal }),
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
      expect.objectContaining({ timeoutMs: expect.any(Number), signal: controller.signal }),
    )
  })

  it('discovers candidates with repository, ref and wildcard patterns', async () => {
    const items: SkillItem[] = [
      {
        name: 'fresh',
        description: 'Fresh skill',
        repository: 'https://github.com/acme/skills.git',
        ref: 'refs/heads/main',
        path: 'skills/fresh',
        commit: '1111111111111111',
        status: 'available',
      },
    ]
    respond({ items })

    await expect(
      discoverEnvironmentSkills('env-1', {
        repository: 'https://github.com/acme/skills.git',
        ref: 'main',
        patterns: ['*'],
      }),
    ).resolves.toEqual(items)
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: {
          action: 'discover',
          repository: 'https://github.com/acme/skills.git',
          ref: 'main',
          patterns: ['*'],
        },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number) }),
    )
  })

  it('adds only explicitly named skills at the confirmed commit', async () => {
    const items: SkillItem[] = [{ name: 'fresh', status: 'installed' }]
    respond({ items })
    const controller = new AbortController()

    await expect(
      addEnvironmentSkills(
        'env-1',
        {
          repository: 'https://github.com/acme/skills.git',
          ref: 'refs/heads/main',
          commit: '1111111111111111',
          names: ['fresh'],
        },
        controller.signal,
      ),
    ).resolves.toEqual(items)
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: {
          action: 'add',
          repository: 'https://github.com/acme/skills.git',
          ref: 'refs/heads/main',
          commit: '1111111111111111',
          names: ['fresh'],
        },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number), signal: controller.signal }),
    )
  })

  it('checks updates with an optional exact name filter', async () => {
    respond({ items: [{ name: 'review', status: 'update', targetCommit: '2222' }] })

    await checkEnvironmentSkills('env-1', { names: ['review'] })
    expect(execute).toHaveBeenLastCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: { action: 'check', names: ['review'] },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number) }),
    )

    await checkEnvironmentSkills('env-1')
    expect(execute).toHaveBeenLastCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: { action: 'check' },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number) }),
    )
  })

  it('updates one skill with its target commit and current content hash expectation', async () => {
    respond({ items: [{ name: 'review', status: 'current' }] })
    const controller = new AbortController()

    await expect(
      updateEnvironmentSkill(
        'env-1',
        { name: 'review', commit: '2222222222222222', contentHash: 'sha256:1' },
        controller.signal,
      ),
    ).resolves.toEqual([{ name: 'review', status: 'current' }])
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: {
          action: 'update',
          names: ['review'],
          commit: '2222222222222222',
          expected: { review: 'sha256:1' },
        },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number), signal: controller.signal }),
    )
  })

  it('removes one skill with its current content hash expectation', async () => {
    respond({ items: [{ name: 'review', status: 'removed' }] })

    await expect(
      removeEnvironmentSkill('env-1', { name: 'review', contentHash: 'sha256:1' }),
    ).resolves.toEqual([{ name: 'review', status: 'removed' }])
    expect(execute).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/skills',
      expect.objectContaining({
        path: { environmentId: 'env-1' },
        body: {
          action: 'remove',
          names: ['review'],
          expected: { review: 'sha256:1' },
        },
      }),
      expect.objectContaining({ timeoutMs: expect.any(Number) }),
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
      expect.objectContaining({ timeoutMs: expect.any(Number), signal: controller.signal }),
    )
  })

  it('exposes stable environment resource query keys', () => {
    expect(environmentResourceQueryKeys.skills('env-1')).toEqual([
      'environments',
      'skills',
      'env-1',
    ])
    expect(environmentResourceQueryKeys.localRuntimes('env-1')).toEqual([
      'environments',
      'local-runtimes',
      'env-1',
    ])
  })
})
