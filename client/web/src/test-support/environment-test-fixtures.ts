import type {
  ChatSpaceEnvironmentDTO,
  EnvironmentDefinitionDTO,
  EnvironmentDTO,
  EnvironmentRuntimeConfigurationDTO,
  EnvironmentRuntimeStatusDTO,
  EnvironmentUpdateProgressDTO,
} from '@/shared/api/generated/contracts'

/** 完整卡片默认配置：可选字段可空；proxy null 表示直连。 */
export function testDaemonConfig(overrides: Partial<EnvironmentDefinitionDTO> = {}): EnvironmentDefinitionDTO {
  return {
    localAgent: null,
    bashExecutable: null,
    builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    proxyUrl: null,
    ...overrides,
  }
}

export function testChatSpaceEnvironment(
  overrides: Partial<ChatSpaceEnvironmentDTO> = {},
): ChatSpaceEnvironmentDTO {
  return {
    id: 'env-1',
    name: 'env',
    ownerId: 'user-1',
    sharedInSpace: false,
    status: 'READY',
    statusExpiresAt: null,
    capabilities: [],
    ...overrides,
  }
}

export function testEnvironment(overrides: Partial<EnvironmentDTO> = {}): EnvironmentDTO {
  return {
    id: 'env-1',
    name: 'env',
    note: null,
    relayOnly: false,
    variables: {},
    mcpServerIds: [],
    skillPackageIds: [],
    daemonConfig: testDaemonConfig(),
    status: 'READY',
    statusExpiresAt: null,
    lastSeenAt: null,
    configurationProblems: [],
    capabilities: [],
    version: '1',
    createdAt: 1_784_505_600_000,
    updatedAt: 1_784_505_600_000,
    ...overrides,
  }
}

export interface TestRuntimeOptions {
  revision?: string
  daemonVersion?: string
  update?: EnvironmentUpdateProgressDTO | null
  configuration?: EnvironmentRuntimeConfigurationDTO
}

/** 运行快照默认与卡片 version 1 对齐；各用例可显式构造旧版本、失败或未知状态。 */
export function testRuntimeStatus(options: TestRuntimeOptions = {}): EnvironmentRuntimeStatusDTO {
  return {
    revision: options.revision ?? '1',
    status: {
      daemonVersion: options.daemonVersion ?? '1.2.3',
      update: options.update ?? null,
      configuration: options.configuration ?? {
        appliedVersion: '1',
        proxyUrl: null,
        error: null,
      },
    },
  }
}
