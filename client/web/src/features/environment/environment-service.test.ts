import { afterEach, describe, expect, it, vi } from 'vitest'
import { mcpService } from '@/shared/api/mcp-service'
import { skillPackageService } from '@/shared/api/skill-package-service'
import { request } from '@/shared/api/client'
import type {
  EnvironmentEventDTO,
  EnvironmentRuntimeStatusDTO,
  EnvironmentUpdateStartDTO,
} from '@/shared/api/generated/contracts'
import { environmentService as service } from '@/features/environment/environment-service'
import {
  testDaemonConfig,
  testEnvironment,
  testRuntimeStatus,
} from '@/test-support/environment-test-fixtures'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const apiRequest = vi.mocked(request)

afterEach(() => apiRequest.mockReset())

describe('environmentService', () => {
  it('loads personal MCP servers and skill packages with cancellation', async () => {
    const { signal } = new AbortController()
    apiRequest.mockResolvedValue([])
    await mcpService.list(signal)
    await skillPackageService.list(signal)
    expect(apiRequest).toHaveBeenCalledWith('GET /api/platform/mcp-servers', {}, { signal })
    expect(apiRequest).toHaveBeenCalledWith('GET /api/platform/skill-packages', {}, { signal })
  })

  /** 测试意图：创建请求一次提交完整卡片属性。 */
  it('creates a full environment card', async () => {
    const card = testEnvironment({ name: 'dev' })
    apiRequest.mockResolvedValue(card)
    const daemonConfig = testDaemonConfig({ proxyUrl: 'http://127.0.0.1:7890' })
    const result = await service.createEnvironment({
      mcpServerIds: ['1'], skillPackageIds: [],
      name: 'dev',
      note: 'note',
      daemonConfig,
    })
    expect(apiRequest).toHaveBeenCalledWith('POST /api/platform/environments', {
      body: { mcpServerIds: ['1'], skillPackageIds: [], name: 'dev', note: 'note', daemonConfig },
    })
    expect(result).toEqual(card)
  })

  /** 测试意图：PUT 整体替换 note 与 daemonConfig，并携带 CAS 版本；请求不含 name。 */
  it('updates card configuration with the expected version', async () => {
    apiRequest.mockResolvedValue(testEnvironment({ version: '9' }))
    const daemonConfig = testDaemonConfig()
    expect(
      await service.updateEnvironment('9007199254740993', {
        mcpServerIds: [], skillPackageIds: ['2'],
        expectedVersion: '8',
        note: 'new note',
        relayOnly: false,
        daemonConfig,
      }),
    ).toEqual(testEnvironment({ version: '9' }))
    expect(apiRequest).toHaveBeenCalledWith('PUT /api/platform/environments/{environmentId}', {
      path: { environmentId: '9007199254740993' },
      body: { mcpServerIds: [], skillPackageIds: ['2'], expectedVersion: '8', note: 'new note', relayOnly: false, daemonConfig },
    })
  })

  /** 测试意图：验证 Environment 列表查询命中平台环境资源。 */
  it('lists environments from the platform resource', async () => {
    apiRequest.mockResolvedValue([])
    const { signal } = new AbortController()
    await service.listEnvironments(signal)
    expect(apiRequest).toHaveBeenCalledWith('GET /api/platform/environments', {}, { signal })
  })

  /** 测试意图：验证单个 Environment 详情以路径参数定位。 */
  it('gets a single environment by its identifier', async () => {
    apiRequest.mockResolvedValue(testEnvironment())
    await service.getEnvironment('30')
    expect(apiRequest).toHaveBeenCalledWith('GET /api/platform/environments/{environmentId}', {
      path: { environmentId: '30' },
    })
  })

  /** 测试意图：绑定码接口只提交 CAS 版本，不把凭据放入安装脚本请求。 */
  it('issues a one-time bind code', async () => {
    const issued = { code: 'bind-code', expiresAt: 1_791_191_100_000 }
    apiRequest.mockResolvedValue(issued)
    const result = await service.createBindCode('9007199254740993', '8')
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/bind-codes',
      { path: { environmentId: '9007199254740993' }, body: { expectedVersion: '8' } },
    )
    expect(result).toEqual(issued)
  })

  /** 测试意图：删除 Environment 用 query 传递 expectedVersion。 */
  it('deletes an environment with the expected version', async () => {
    apiRequest.mockResolvedValue(undefined)
    await service.deleteEnvironment('30', '3')
    expect(apiRequest).toHaveBeenCalledWith('DELETE /api/platform/environments/{environmentId}', {
      path: { environmentId: '30' },
      query: { expectedVersion: '3' },
    })
  })

  /** 测试意图：事件列表按路径参数定位环境。 */
  it('lists environment events by identifier', async () => {
    const events: EnvironmentEventDTO[] = [
      {
        occurredAt: 1_759_000_000_000,
        level: 'INFO',
        type: 'READY',
        message: 'Connected',
      },
    ]
    apiRequest.mockResolvedValue(events)
    const result = await service.listEnvironmentEvents('9223372036854775807')
    expect(apiRequest).toHaveBeenCalledWith(
      'GET /api/platform/environments/{environmentId}/events',
      { path: { environmentId: '9223372036854775807' } },
    )
    expect(result).toEqual(events)
  })

  /** 测试意图：runtime 快照包含完整配置状态，不做旧形状降级。 */
  it('reads the current runtime snapshot with configuration state', async () => {
    const runtime: EnvironmentRuntimeStatusDTO = testRuntimeStatus({
      revision: '7',
      daemonVersion: '1.2.3',
      update: {
        targetVersion: '1.3.0',
        downloadedBytes: '8388608',
        totalBytes: null,
      },
      configuration: {
        appliedVersion: '7',
        proxyUrl: 'http://127.0.0.1:7890',
        error: null,
      },
    })
    apiRequest.mockResolvedValue(runtime)
    const result = await service.getEnvironmentRuntime('9007199254740993')
    expect(apiRequest).toHaveBeenCalledWith(
      'GET /api/platform/environments/{environmentId}/runtime',
      { path: { environmentId: '9007199254740993' } },
    )
    expect(result).toEqual(runtime)
  })

  it('rejects selectors and noncanonical environment IDs before sending', () => {
    for (const id of ['01', '0', '9223372036854775808', 'abc00000-0000-4000-8000-000000000001.30']) {
      expect(() => service.startEnvironmentUpdate(id)).toThrow('Invalid environmentId')
    }
  })

  it('starts a managed daemon update and returns command status with the snapshot', async () => {
    const started: EnvironmentUpdateStartDTO = {
      commandStatus: 'SENT_UNCONFIRMED',
      runtimeStatus: testRuntimeStatus({ revision: '8', daemonVersion: '1.2.3' }),
    }
    apiRequest.mockResolvedValue(started)
    const result = await service.startEnvironmentUpdate('9007199254740993')
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/platform/environments/{environmentId}/update-daemon',
      { path: { environmentId: '9007199254740993' } },
    )
    expect(result).toEqual(started)
  })
})
