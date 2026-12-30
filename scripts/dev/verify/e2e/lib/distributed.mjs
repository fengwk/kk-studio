/** 双节点 distributed capability 的最小上下文工具（Node 原生，无依赖）。 */

import { execFileSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'

import { REPO_ROOT } from '../../../lib/repo-root.mjs'
import { requireEnvironmentId } from './daemon-binding.mjs'
import { assert, assertDecimalVersion, httpJson } from './http.mjs'
import { redactSecrets } from './redact.mjs'

export const NODE_IDS = ['a', 'b']
export const ENV_A_ID = '32'
export const ENV_B_ID = '33'
export const ENV_C_ID = '34'
export const RTC_UPLOAD_CWD = '/workspace'
export const DISTRIBUTED_PROJECT_NAME = process.env.DISTRIBUTED_PROJECT_NAME || 'z0-distributed-stack'
const NODE_ORIGINS = { a: 'https://daemon-ingress:8444', b: 'https://daemon-ingress:8445' }
const UUID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/

export function assertDistributedId(value, label) {
  assertDecimalVersion(value, label)
  assert(value !== '0', `${label} must be positive`)
  return value
}

function query(sql, variables, { exec = execFileSync, timeout = 10_000 } = {}) {
  return exec('docker', [
    'exec', '-i', `${DISTRIBUTED_PROJECT_NAME}-postgres-1`, 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1',
    '-U', 'kk_studio', '-d', 'kk_studio_distributed',
    ...Object.entries(variables).flatMap(([key, value]) => ['-v', `${key}=${value}`]),
  ], { input: sql, encoding: 'utf8', timeout }).trim()
}

// The browser projection hides route fencing data. Require both the connection and its registration to be live.
export function readDistributedReadyLease(environmentId, options) {
  const result = query(`SELECT c.cluster_node_id, c.route_generation, c.daemon_instance_id, n.internal_url
    FROM environment_connection c JOIN cluster_node n ON n.id = c.cluster_node_id
    WHERE c.environment_id = :'environment_id' AND c.status = 'READY'
      AND c.lease_until > now() AND n.lease_until > now();`,
  { environment_id: requireEnvironmentId(environmentId) }, options)
  if (!result) return null
  const [owner, generation, daemonInstanceId, origin] = result.split('|')
  const node = NODE_IDS.find((id) => NODE_ORIGINS[id] === origin)
  assert(node && [owner, generation, daemonInstanceId].every((id) => UUID.test(id)), 'invalid distributed READY registration')
  return { owner, generation, daemonInstanceId, node }
}

export async function readDistributedDeployment(ctx) {
  const [a, b] = await Promise.all(NODE_IDS.map((node) => ctx.callNode(node, 'GET', '/api/auth/deployment')))
  const deploymentId = a.json?.deploymentId
  assert(typeof deploymentId === 'string' && UUID.test(deploymentId), 'invalid Studio deployment ID')
  assert(b.json?.deploymentId === deploymentId, 'both App nodes must serve the same deployment')
  return deploymentId
}

/** Check the numeric Studio receipt and separate UUID handle in the target Daemon's managed Temp directory. */
export function assertDistributedTempUpload({ deploymentId, spaceId, operation, target }, options) {
  assertDistributedId(spaceId, 'Temp space ID')
  assert(typeof operation.operationId === 'string' && UUID.test(operation.operationId), 'invalid upload operation ID')
  const filename = `rtc-probe-${operation.operationId}.txt`
  const result = query(`SELECT id, environment_id, managed_entry_id, cwd, size_bytes FROM temp_upload
    WHERE space_id = :'space' AND filename = :'filename';`, { space: spaceId, filename }, options)
  if (!target) {
    assert(!result, `unexpected persisted Temp receipt for ${operation.role}`)
    return
  }
  const [receipt, environmentId, managedEntryId, cwd, size] = result.split('|')
  assert(assertDistributedId(operation.receipt, 'Temp receipt ID') === receipt
    && requireEnvironmentId(target.environmentId) === environmentId
    && cwd === RTC_UPLOAD_CWD && UUID.test(managedEntryId), `unexpected persisted Temp receipt for ${operation.role}`)
  assertDistributedId(size, 'Temp byte count')
  assert(typeof deploymentId === 'string' && UUID.test(deploymentId), 'invalid Temp deployment ID')
  const file = path.posix.join(cwd, '.kk-studio', 'temp', deploymentId, environmentId, managedEntryId, filename)
  const exec = options?.exec ?? execFileSync
  const diskSize = exec('docker', ['exec', target.container, 'stat', '-c', '%s', '--', file], {
    encoding: 'utf8', timeout: 10_000,
  }).trim()
  assert(diskSize === size, `managed Temp byte count mismatch for ${operation.role}`)
}

/**
 * 查询分布式 PostgreSQL 中各 Environment 的 owner 与状态。
 * 返回各节点的实例 ID 映射以及各环境当前的持有节点（'a'|'b'|null）；查询失败直接抛出。
 */
export function queryDistributedEnvironmentOwners(options = {}) {
  const output = query(`SELECT c.environment_id, c.cluster_node_id, c.status
    FROM environment_connection c JOIN cluster_node n ON n.id = c.cluster_node_id
    WHERE c.lease_until > now() AND n.lease_until > now();`, {}, options)

  const rows = output
    .split('\n')
    .filter(Boolean)
    .map((line) => {
      const [envId, ownerNodeId, status] = line.split('|')
      return { envId, ownerNodeId, status }
    })

  const envA = rows.find((r) => r.envId === ENV_A_ID)
  const envB = rows.find((r) => r.envId === ENV_B_ID)
  const envC = rows.find((r) => r.envId === ENV_C_ID)

  const nodeAInstanceId = envA?.ownerNodeId || null
  const nodeBInstanceId = envB?.ownerNodeId || null

  let envCOwner = null
  if (envC?.ownerNodeId && envC.status === 'READY') {
    if (nodeAInstanceId && envC.ownerNodeId === nodeAInstanceId) envCOwner = 'a'
    else if (nodeBInstanceId && envC.ownerNodeId === nodeBInstanceId) envCOwner = 'b'
  }

  return {
    nodeAInstanceId,
    nodeBInstanceId,
    envCOwner,
    statusC: envC?.status || null,
  }
}

/** Attempts outlive the ToolInvocation row, which the product removes after materializing its result. */
export function readDistributedRemoteAttempts(threadId, invocationId, options) {
  const result = query(`SELECT execution_id, attempt, status FROM harness_execution_exit
    WHERE thread_id = :'thread' AND invocation_id = :'invocation' AND kind = 'REMOTE'
    ORDER BY attempt, execution_id;`, {
    thread: assertDistributedId(threadId, 'Thread ID'),
    invocation: assertDistributedId(invocationId, 'Tool invocation ID'),
  }, options)
  if (!result) return []
  return result.split('\n').map((line) => {
    const [executionId, attempt, status] = line.split('|')
    return { executionId: assertDistributedId(executionId, 'REMOTE execution ID'), attempt, status }
  })
}

/** 分布式测试栈受限控制命令白名单（只允许 DB 故障注入与状态检查，拒绝任意命令）。 */
export const ALLOWED_DISTRIBUTED_COMMANDS = Object.freeze([
  'disconnect-db-a',
  'reconnect-db-a',
  'status',
  'stop-app-a',
  'stop-app-b',
  'start-app-a',
  'start-app-b',
  'kill-app-a',
  'kill-app-b',
  'crash-restart-daemon-c',
  'replace-daemon-b',
  'restore-daemon-b',
])

/**
 * 构造双节点 baseUrls。baseUrl 是 node A，baseUrlB 是 node B；
 * 任一缺失都视为 distributed capability 未启用，返回 null。
 */
export function createBaseUrls(baseUrl, baseUrlB) {
  if (!baseUrl || !baseUrlB) return null
  return { a: baseUrl.replace(/\/$/, ''), b: baseUrlB.replace(/\/$/, '') }
}

/**
 * 构造按节点路由的 HTTP 调用器。node 只接受 'a'|'b'，
 * 复用 httpJson 的方法/路径/超时语义，不引入新的传输层。
 */
export function createNodeCall(baseUrls) {
  return async (node, method, requestPath, body, timeoutMs, headers) => {
    if (node !== 'a' && node !== 'b') {
      throw new Error(`callNode: unknown node '${node}', expected 'a' or 'b'`)
    }
    return httpJson(baseUrls[node], method, requestPath, body, timeoutMs, headers)
  }
}

/** distributed case 前置守卫：缺少双节点上下文时 fail fast。 */
export function assertDistributedContext(ctx) {
  if (!ctx.baseUrls) {
    throw new Error(`case '${ctx.caseId}' requires the distributed capability (--base-url-b missing)`)
  }
  for (const node of NODE_IDS) {
    if (!ctx.baseUrls[node]) {
      throw new Error(`case '${ctx.caseId}' is missing base URL for node ${node}`)
    }
  }
}

/**
 * 执行受限的分布式测试控制命令（固定白名单守卫，复用 scripts/dev/verify/e2e/distributed.sh）。
 * 严禁通过 options 覆盖命令白名单。
 */
export function runDistributedCommand(command, options = {}) {
  if (!ALLOWED_DISTRIBUTED_COMMANDS.includes(command)) {
    throw new Error(
      `runDistributedCommand: command '${command}' is not allowed, expected one of: ${ALLOWED_DISTRIBUTED_COMMANDS.join(', ')}`,
    )
  }
  const repoRoot = options.repoRoot || REPO_ROOT
  const exec = options.exec || execFileSync
  const scriptPath = path.join(repoRoot, 'scripts/dev/verify/e2e/distributed.sh')
  return exec(scriptPath, [command], {
    cwd: repoRoot,
    encoding: 'utf8',
    timeout: options.timeout || 30_000,
    stdio: options.stdio || ['ignore', 'pipe', 'pipe'],
  })
}

/**
 * App 的文件日志不在 docker logs 中；在销毁前复制 /app/logs，只把脱敏后的文本写入报告。
 * 原始文件在临时目录中暂存并始终删除；缺失容器/目录不阻断其他节点的日志采集。
 */
export function copyDistributedAppLogs(runDir, options = {}) {
  const exec = options.exec || execFileSync
  const composeFile = path.join(options.repoRoot || REPO_ROOT, 'deploy/distributed/compose.yaml')
  for (const service of ['app-a', 'app-b']) {
    const staging = mkdtempSync(path.join(tmpdir(), 'kk-studio-app-logs-'))
    try {
      const commandOptions = { encoding: 'utf8', timeout: 30_000, stdio: ['ignore', 'pipe', 'ignore'] }
      const container = exec('docker', ['compose', '-p', DISTRIBUTED_PROJECT_NAME, '-f', composeFile, 'ps', '-q', service],
        commandOptions).trim()
      if (!container) continue
      exec('docker', ['cp', `${container}:/app/logs/.`, staging], commandOptions)
      copyRedactedLogs(staging, path.join(runDir, 'logs', `distributed-${service}`))
    } catch {
      // 尽力采集：某个节点已销毁或没有日志目录时仍继续另一个节点。
    } finally {
      rmSync(staging, { recursive: true, force: true })
    }
  }
}

function copyRedactedLogs(source, dest) {
  mkdirSync(dest, { recursive: true })
  for (const entry of readdirSync(source, { withFileTypes: true })) {
    const src = path.join(source, entry.name)
    const target = path.join(dest, entry.name)
    if (entry.isDirectory()) copyRedactedLogs(src, target)
    // 不跟随 symlink；二进制压缩归档不能直接按文本脱敏，不复制进报告。
    else if (entry.isFile() && entry.name.endsWith('.log')) {
      writeFileSync(target, redactSecrets(readFileSync(src, 'utf8')), 'utf8')
    }
  }
}
