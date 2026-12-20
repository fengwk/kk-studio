import { ApiError, executeFetch } from '@/shared/api/client'

/** 环境技能条目：状态由后端管理接口返回，前端只按状态呈现与选择可用操作。 */
export interface SkillItem {
  name: string
  description?: string
  repository?: string
  ref?: string
  path?: string
  commit?: string
  contentHash?: string
  targetCommit?: string
  status: string
}

/** 当前主机探测到的原生运行时；只描述安装与支持事实，不代表另一套 Agent 定义。 */
export interface LocalRuntime {
  runtime: string
  version: string
  installed: boolean
  supported: boolean
  nativeAgent: boolean
}

export type RuntimeInventoryKind = 'skills' | 'commands' | 'tools' | 'mcpServers' | 'models'

export interface RuntimeInventoryItem {
  name: string
  description?: string
}

export interface RuntimeInventory {
  status: 'ok' | 'unsupported' | 'unavailable'
  partial: boolean
  items: RuntimeInventoryItem[]
}

export interface EnvironmentSkillsActionRequest {
  action: 'list' | 'discover' | 'add' | 'check' | 'update' | 'remove'
  repository?: string
  ref?: string
  commit?: string
  names?: string[]
  patterns?: string[]
  expected?: Record<string, string>
}

export interface DiscoverEnvironmentSkillsInput {
  repository: string
  ref?: string
  names?: string[]
  patterns?: string[]
}

export interface AddEnvironmentSkillsInput {
  repository: string
  ref?: string
  commit: string
  names: string[]
}

export interface CheckEnvironmentSkillsInput {
  names?: string[]
}

export interface UpdateEnvironmentSkillInput {
  name: string
  commit: string
  contentHash: string
}

export interface RemoveEnvironmentSkillInput {
  name: string
  contentHash: string
}

export const environmentResourceQueryKeys = {
  skills: (environmentId: string) => ['environments', 'skills', environmentId] as const,
  localRuntimes: (environmentId: string) => ['environments', 'local-runtimes', environmentId] as const,
}

const ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS = 30_000
const ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS = 120_000
const RUNTIME_INVENTORY_TIMEOUT_MS = 60_000

function environmentResourcePath(environmentId: string, suffix: string): string {
  return `/api/platform/environments/${encodeURIComponent(environmentId)}${suffix}`
}

function invalidResponse(): ApiError {
  return new ApiError('Unexpected environment resource response', undefined, 'unexpected_response')
}

function compactSkillsBody(body: EnvironmentSkillsActionRequest): EnvironmentSkillsActionRequest {
  const compact: EnvironmentSkillsActionRequest = { action: body.action }
  if (body.repository !== undefined) compact.repository = body.repository
  if (body.ref !== undefined) compact.ref = body.ref
  if (body.commit !== undefined) compact.commit = body.commit
  if (body.names !== undefined) compact.names = body.names
  if (body.patterns !== undefined) compact.patterns = body.patterns
  if (body.expected !== undefined) compact.expected = body.expected
  return compact
}

function parseSkillItem(value: unknown): SkillItem {
  if (value === null || typeof value !== 'object') throw invalidResponse()
  const raw = value as Record<string, unknown>
  if (typeof raw.name !== 'string' || typeof raw.status !== 'string') throw invalidResponse()
  const item: SkillItem = { name: raw.name, status: raw.status }
  const optionalFields = [
    'description',
    'repository',
    'ref',
    'path',
    'commit',
    'contentHash',
    'targetCommit',
  ] as const
  for (const field of optionalFields) {
    const fieldValue = raw[field]
    if (typeof fieldValue === 'string') {
      item[field] = fieldValue
    }
  }
  return item
}

async function executeSkillsAction(
  environmentId: string,
  body: EnvironmentSkillsActionRequest,
  signal: AbortSignal | undefined,
  timeoutMs: number,
): Promise<SkillItem[]> {
  const response = await executeFetch<{ items?: unknown }>(
    environmentResourcePath(environmentId, '/skills'),
    {
      method: 'POST',
      body: compactSkillsBody(body),
      signal,
      timeoutMs,
      responseType: 'json',
    },
  )
  if (response === null || typeof response !== 'object' || !Array.isArray(response.items)) {
    throw invalidResponse()
  }
  return response.items.map(parseSkillItem)
}

export function listEnvironmentSkills(
  environmentId: string,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    { action: 'list' },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

export function discoverEnvironmentSkills(
  environmentId: string,
  input: DiscoverEnvironmentSkillsInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'discover',
      repository: input.repository,
      ref: input.ref,
      names: input.names,
      patterns: input.patterns,
    },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

export function addEnvironmentSkills(
  environmentId: string,
  input: AddEnvironmentSkillsInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'add',
      repository: input.repository,
      ref: input.ref,
      commit: input.commit,
      names: input.names,
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

export function checkEnvironmentSkills(
  environmentId: string,
  input: CheckEnvironmentSkillsInput = {},
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    { action: 'check', names: input.names },
    signal,
    ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
  )
}

/** 单次只更新一个技能，并提交确认过的目标提交与当前内容摘要。 */
export function updateEnvironmentSkill(
  environmentId: string,
  input: UpdateEnvironmentSkillInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'update',
      names: [input.name],
      commit: input.commit,
      expected: { [input.name]: input.contentHash },
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

/** 单次只删除一个受管技能，并携带当前内容摘要防止覆盖其他修改。 */
export function removeEnvironmentSkill(
  environmentId: string,
  input: RemoveEnvironmentSkillInput,
  signal?: AbortSignal,
): Promise<SkillItem[]> {
  return executeSkillsAction(
    environmentId,
    {
      action: 'remove',
      names: [input.name],
      expected: { [input.name]: input.contentHash },
    },
    signal,
    ENVIRONMENT_RESOURCE_WRITE_TIMEOUT_MS,
  )
}

export async function listLocalRuntimes(
  environmentId: string,
  signal?: AbortSignal,
): Promise<LocalRuntime[]> {
  const response = await executeFetch<unknown>(
    environmentResourcePath(environmentId, '/local-runtimes'),
    {
      method: 'GET',
      signal,
      timeoutMs: ENVIRONMENT_RESOURCE_READ_TIMEOUT_MS,
      responseType: 'json',
    },
  )
  if (!Array.isArray(response)) throw invalidResponse()
  return response.map(parseLocalRuntime)
}

function parseLocalRuntime(value: unknown): LocalRuntime {
  if (value === null || typeof value !== 'object') throw invalidResponse()
  const raw = value as Record<string, unknown>
  if (
    typeof raw.runtime !== 'string'
    || typeof raw.version !== 'string'
    || typeof raw.installed !== 'boolean'
    || typeof raw.supported !== 'boolean'
    || typeof raw.nativeAgent !== 'boolean'
  ) {
    throw invalidResponse()
  }
  return {
    runtime: raw.runtime,
    version: raw.version,
    installed: raw.installed,
    supported: raw.supported,
    nativeAgent: raw.nativeAgent,
  }
}

export async function getLocalRuntimeInventory(
  environmentId: string,
  runtime: string,
  input: { cwd: string; kind: RuntimeInventoryKind },
  signal?: AbortSignal,
): Promise<RuntimeInventory> {
  const response = await executeFetch<unknown>(
    environmentResourcePath(
      environmentId,
      `/local-runtimes/${encodeURIComponent(runtime)}/inventory`,
    ),
    {
      method: 'POST',
      body: { cwd: input.cwd, kind: input.kind },
      signal,
      timeoutMs: RUNTIME_INVENTORY_TIMEOUT_MS,
      responseType: 'json',
    },
  )
  return parseRuntimeInventory(response)
}

function parseRuntimeInventory(value: unknown): RuntimeInventory {
  if (value === null || typeof value !== 'object') throw invalidResponse()
  const raw = value as Record<string, unknown>
  if (
    (raw.status !== 'ok' && raw.status !== 'unsupported' && raw.status !== 'unavailable')
    || typeof raw.partial !== 'boolean'
    || !Array.isArray(raw.items)
  ) {
    throw invalidResponse()
  }
  return {
    status: raw.status,
    partial: raw.partial,
    items: raw.items.map((item) => {
      if (item === null || typeof item !== 'object') throw invalidResponse()
      const rawItem = item as Record<string, unknown>
      if (typeof rawItem.name !== 'string') throw invalidResponse()
      return {
        name: rawItem.name,
        ...(typeof rawItem.description === 'string' ? { description: rawItem.description } : {}),
      }
    }),
  }
}
