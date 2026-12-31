import { deepStrictEqual } from 'node:assert/strict'
import { assert, assertExactFields, expectHttpError, HttpError, cid } from '../lib/http.mjs'
import { environmentSelector, requireEnvironmentId } from '../lib/daemon-binding.mjs'
import { daemonConfigFixture, environmentCreateBody, deleteEnvironmentFixture, deleteMcpServerFixture, OFFLINE_ENVIRONMENT_FIELDS } from '../lib/fixtures.mjs'
import { createCaseAdder } from '../lib/registry.mjs'

export const cases = []
const registerCase = createCaseAdder(cases)

registerCase({
  id: 'environment.card_config_cas_roundtrip',
  level: 'L1',
  title: 'Environment 卡片 daemonConfig（不含连接 origin）PUT CAS 持久化与往返',
  docs: 'POST /api/platform/environments 以 name、note 与 daemonConfig 创建卡片；PUT /api/platform/environments/{id} 用 expectedVersion 整体替换 note+relayOnly+daemonConfig 并显式提交空的 MCP 与 Skill 包选择，精确往返 Bash、代理、LocalAgent 并发数及全局 AGENTS.md 路径（空列表禁用全局规则）；stale 版本 409，成功 PUT（含相同内容）推进版本；卡片不接受 LSP 配置，非法/缺失 daemonConfig 与未知字段返回 400 且不写入、不回显提交值；离线卡片按当前版本直接删除',
  async run(ctx) {
    const name = `e2e-card-cfg-${cid().slice(0, 8)}`
    const note = 'e2e environment note'
    const daemonConfig = daemonConfigFixture({
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md', '/etc/kk-e2e/AGENTS.md'],
      localAgent: { maxConcurrentSessions: 3 },
    })
    const { json: created } = await ctx.call('POST', '/api/platform/environments', { name, note, daemonConfig })
    const environmentId = requireEnvironmentId(created.id)
    let version = String(created.version)
    const path = `/api/platform/environments/${encodeURIComponent(environmentId)}`

    try {
      assert(created.name === name, 'created environment must retain name')
      assert(created.note === note, 'created environment must retain note')
      assert(created.relayOnly === false, 'created environment must default to relayOnly=false')
      deepStrictEqual(created.daemonConfig, daemonConfig)
      const fields = { note, relayOnly: false, mcpServerIds: [], skillPackageIds: [] }
      await expectHttpError(
        () => ctx.call('PUT', path, { ...fields, expectedVersion: '999999', daemonConfig }),
        { status: 409, code: 'version_conflict' },
      )
      const { json: saved } = await ctx.call('PUT', path, {
        ...fields,
        expectedVersion: version,
        daemonConfig,
      })
      assert(saved.id === environmentId, 'PUT must keep the card identity')
      assert(saved.relayOnly === false, 'PUT must persist relayOnly')
      deepStrictEqual(saved.daemonConfig, daemonConfig)
      assert(String(saved.version) === String(BigInt(version) + 1n), 'identical PUT must advance version exactly once')
      version = String(saved.version)

      const noGlobalRules = { ...daemonConfig, builtinAgentsMdPaths: [] }
      const { json: repeated } = await ctx.call('PUT', path, {
        ...fields,
        expectedVersion: version,
        daemonConfig: noGlobalRules,
      })
      assert(repeated.relayOnly === false, 'repeated PUT must preserve relayOnly')
      deepStrictEqual(repeated.daemonConfig, noGlobalRules)
      assert(String(repeated.version) === String(BigInt(version) + 1n), 'explicit PUT must advance version exactly once')
      version = String(repeated.version)

      const { json: detail } = await ctx.call('GET', path)
      deepStrictEqual(detail.daemonConfig, noGlobalRules)
      assert(detail.note === note, 'note must round-trip')
      assert(detail.relayOnly === false, 'relayOnly must round-trip')

      const update = { ...fields, expectedVersion: version }
      const lsp = { servers: { jdtls: { command: ['/opt/jdk/bin/jdtls'], extensions: ['.java'] } } }
      const invalidBodies = [
        { ...update, daemonConfig: { ...daemonConfig, lsp } },
        { ...update, daemonConfig: { ...daemonConfig, proxyUrl: 'ftp://nope' } },
        { ...update, daemonConfig: null },
        update,
        { ...update, daemonConfig: { ...daemonConfig, unknown: '/opt/jdk' } },
        { ...update, daemonConfig, unknownField: '/opt/jdk' },
      ]
      for (const body of invalidBodies) {
        const error = await expectHttpError(() => ctx.call('PUT', path, body), { status: 400, code: 'validation' })
        assert(!String(error.body).includes('ftp://nope'), 'validation error must not echo submitted values')
        assert(!String(error.body).includes('/opt/jdk'), 'validation error must not echo submitted values')
      }
      const { json: after } = await ctx.call('GET', path)
      assert(String(after.version) === version, 'invalid PUT must not advance version')
      deepStrictEqual(after.daemonConfig, noGlobalRules)
      await expectHttpError(
        () => ctx.call('PUT', path, { ...update, expectedVersion: '0', daemonConfig }),
        { status: 409, code: 'version_conflict' },
      )
    } finally {
      await deleteEnvironmentFixture(ctx, environmentId)
    }
  },
})

registerCase({
  id: 'environment.mcp_secret_status',
  level: 'L1',
  title: '个人 Environment MCP 凭据状态',
  docs: 'Environment GET 只返回所选 MCP ID；个人 MCP GET 保留禁用服务的公开配置，返回秘密键的已配置布尔值但不返回凭据值；不连接 MCP server',
  async run(ctx) {
    const secret = cid()
    const name = `e2e-mcp-${cid().slice(0, 8)}`
    const { json: asset } = await ctx.call('POST', '/api/platform/mcp-servers', {
      name,
      config: {
        type: 'http', url: 'https://mcp.example.test/mcp', enabled: false,
        description: '  Search repositories  ', timeoutSeconds: 45,
        includeTools: ['search', 'archive'], excludeTools: ['archive'],
      },
      secretPatch: { headers: { Authorization: { operation: 'SET', value: secret } } },
    })
    let environmentId
    try {
      const { json: created } = await ctx.call('POST', '/api/platform/environments',
        environmentCreateBody(name, { daemonConfig: {}, mcpServerIds: [asset.id] }))
      environmentId = requireEnvironmentId(created.id)
      const { json: detail } = await ctx.call('GET', `/api/platform/environments/${environmentId}`)
      deepStrictEqual(detail.mcpServerIds, [asset.id])
      deepStrictEqual(detail.skillPackageIds, [])
      deepStrictEqual(detail.daemonConfig, {
        builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions: 4 },
      })
      const { json: saved } = await ctx.call('GET', `/api/platform/mcp-servers/${asset.id}`)
      const server = saved.config
      assert(server?.enabled === false && server.description === 'Search repositories', 'disabled MCP public metadata must round-trip')
      assert(server.timeoutSeconds === 45, 'MCP timeout must round-trip')
      assert(server.includeTools?.join(',') === 'search,archive' && server.excludeTools?.join(',') === 'archive', 'MCP filters must round-trip')
      assert(saved.secretConfigured?.['headers.Authorization'] === true, 'saved header must be configured')
      assert(server?.headers == null && !JSON.stringify([asset, created, detail, saved]).includes(secret), 'MCP secret values must not be returned')
    } finally {
      if (environmentId) await deleteEnvironmentFixture(ctx, environmentId)
      await deleteMcpServerFixture(ctx, asset)
    }
  },
})

function headerValue(headers, name) {
  if (!headers) return undefined
  if (typeof headers.get === 'function') return headers.get(name)
  const found = Object.keys(headers).find((key) => key.toLowerCase() === name.toLowerCase())
  return found == null ? undefined : headers[found]
}

function assertNoStore(headers, label) {
  assert(String(headerValue(headers, 'cache-control') ?? '').toLowerCase().includes('no-store'), `${label} must be Cache-Control no-store`)
}

function assertPlainText(headers, label) {
  const contentType = String(headerValue(headers, 'content-type') ?? '').toLowerCase()
  assert(contentType.includes('text/plain') && /utf-8/i.test(contentType), `${label} must be UTF-8 text/plain`)
  assert(String(headerValue(headers, 'x-content-type-options') ?? '').toLowerCase() === 'nosniff', `${label} must set nosniff`)
}

function instantMillis(value) {
  assert(typeof value === 'number' && Number.isInteger(value) && value >= 0, `invalid epoch-millisecond instant: ${value}`)
  return value
}

export function assertExpiresNearThirtyMinutes(expiresAt, issuedAtMs) {
  const expiresMs = instantMillis(expiresAt)
  const delta = Math.abs(expiresMs - (issuedAtMs + 30 * 60 * 1000))
  assert(delta <= 30 * 1000, `bind code must expire about thirty minutes after issue, deltaMs=${delta}`)
}

function assertWrapperSelector(script, selector, operatingSystem) {
  const windows = operatingSystem === 'windows'
  const assignment = windows ? `$selector = '${selector}'` : `selector='${selector}'`
  const guard = windows ? 'if ($Env -cne $selector)' : '$2 != "$selector"'
  const download = windows ? 'Invoke-WebRequest' : 'curl -q -fsSL'
  assert(script.includes(assignment), 'script must pin the deployment-scoped card selector')
  assert(script.indexOf(guard) >= 0 && script.indexOf(download) > script.indexOf(guard), 'script must check the selector before download')
}

export function assertUninstallScript(script, { selector, secrets, operatingSystem }) {
  assert(typeof script === 'string' && script.length > 0, 'uninstall script must be non-empty text')
  assert(operatingSystem === 'linux' || operatingSystem === 'macos' || operatingSystem === 'windows', `unsupported uninstall OS: ${operatingSystem}`)
  assertWrapperSelector(script, selector, operatingSystem)
  const action = operatingSystem === 'windows' ? '-Command uninstall -Env $selector' : 'uninstall --env "$selector"'
  assert(script.includes(action), 'uninstall must pass the pinned selector to the installer')
  assert(!/--delete-card-data|-DeleteCardData/.test(script), 'default uninstall must preserve card data')
  for (const secret of secrets) {
    assert(!script.includes(secret), 'uninstall script must omit environment secrets and config')
  }
}

/** HTTP errors are reduced to the common machine-readable problem fields before entering E2E reports. */
async function expectProblem(fn, { status, code }) {
  try {
    await fn()
  } catch (error) {
    assert(error instanceof HttpError, `expected HTTP ${status}`)
    assert(error.status === status, `expected HTTP ${status}, got ${error.status}`)
    let problem = null
    try {
      problem = JSON.parse(error.body)
    } catch {
      problem = null
    }
    assert(problem?.code === code, `expected problem code ${code}, got ${problem?.code}`)
    return
  }
  assert(false, `expected HTTP ${status}`)
}

registerCase({
  id: 'environment.bind_code_install_scripts',
  level: 'L1',
  title: 'Environment 绑定码签发与按 OS 安装指引',
  docs: 'POST /api/platform/environments/{id}/bind-codes 使用 expectedVersion 签发 30 分钟有效的一次性 {code,expiresAt}（no-store，不推进 version）；重签使旧绑定码失效；GET /{id}/install-script?os=... 以无 Cookie 的 GET 访问，仅接受 OS；HTTPS 或回环 origin 返回 UTF-8 纯文本官方版本化安装器包装脚本，校验调用方传入的部署 UUID 与环境十进制号组合选择器，不一致时先于下载拒绝；把选择器、版本及 Studio origin 交给官方安装器，不包含绑定码或凭据；非回环 HTTP origin 不可信，脚本不下载内容而只输出“当前 Studio 地址不是 HTTPS，不能用来连接其他电脑。请通过 HTTPS 打开 Studio 后重新复制安装命令。”；绑定码以无 Cookie 的 POST /api/daemon/bind 成功兑换 200 {deploymentId,environmentId,environmentName,daemonToken,studioPublicKey}，公钥是 32 字节 Base64；兑换推进 version，已替换码和同码重放均返回统一 401 BIND_CODE_INVALID；无 Cookie 的 GET /{id}/uninstall-script?os=... 不含秘密且默认保留卡片数据；OS 缺失或非法返回统一项目错误 JSON',
  async run(ctx) {
    const name = `e2e-bind-code-${cid().slice(0, 8)}`
    const note = 'e2e environment note'
    const daemonConfig = {
      bashExecutable: '/usr/local/bin/kk-e2e-test-bash', builtinAgentsMdPaths: [], localAgent: { maxConcurrentSessions: 4 },
    }
    const { json: created } = await ctx.call('POST', '/api/platform/environments', { name, note, daemonConfig })
    const environmentId = requireEnvironmentId(created.id)
    const version = String(created.version)
    const environmentPath = `/api/platform/environments/${encodeURIComponent(environmentId)}`
    const { origin, protocol, hostname } = new URL(ctx.baseUrl)
    const loopback = /^(?:localhost|127(?:\.\d+){3}|\[::1\]|\[::ffff:7f[\da-f]{2}:[\da-f]{1,4}\])$/.test(hostname)
    const trustedOrigin = protocol === 'https:' || (protocol === 'http:' && loopback)

    try {
      assertExactFields(created, OFFLINE_ENVIRONMENT_FIELDS, 'created environment')
      deepStrictEqual(created.mcpServerIds, [])
      deepStrictEqual(created.skillPackageIds, [])
      deepStrictEqual(created.variables, {})
      assertExactFields(created.daemonConfig, Object.keys(daemonConfig), 'created daemonConfig')
      assert(created.daemonConfig.bashExecutable === daemonConfig.bashExecutable, 'created environment must retain the bash path')
      assert(Array.isArray(created.daemonConfig.builtinAgentsMdPaths) && created.daemonConfig.builtinAgentsMdPaths.length === 0, 'created environment must retain the explicit empty AGENTS.md paths')
      assert(created.daemonConfig.localAgent?.maxConcurrentSessions === 4, 'created environment must retain the LocalAgent session limit')
      const { json: identity } = await ctx.call('GET', '/api/auth/deployment')
      assertExactFields(identity, ['deploymentId'], 'Studio deployment identity')
      const selector = environmentSelector(identity.deploymentId, environmentId)
      const issuedAt = Date.now()
      const { json: issued, headers: bindHeaders } = await ctx.call(
        'POST',
        `${environmentPath}/bind-codes`,
        { expectedVersion: version },
      )
      assertNoStore(bindHeaders, 'bind code')
      assertExactFields(issued, ['code', 'expiresAt'], 'bind code response')
      assert(typeof issued.code === 'string' && issued.code.length > 0, 'bind code must be non-empty text')
      assertExpiresNearThirtyMinutes(issued.expiresAt, issuedAt)

      const { json: staleDetail } = await ctx.call('GET', environmentPath)
      assert(String(staleDetail.version) === version, 'issuing a bind code must not advance environment version')
      assertExactFields(staleDetail, OFFLINE_ENVIRONMENT_FIELDS, 'environment detail')

      await expectProblem(() => ctx.callAnonymous('GET', `${environmentPath}/install-script`), { status: 400, code: 'validation' })
      await expectProblem(() => ctx.callAnonymous('GET', `${environmentPath}/install-script?os=solaris`), { status: 400, code: 'validation' })
      for (const operatingSystem of ['linux', 'macos', 'windows']) {
        const { json: script, headers } = await ctx.callAnonymous(
          'GET',
          `${environmentPath}/install-script?os=${operatingSystem}`,
        )
        assert(typeof script === 'string' && script.length > 0, 'install script must be non-empty text')
        assertPlainText(headers, 'install script')
        assertNoStore(headers, 'install script')
        assert(!script.includes(issued.code), 'install script must not contain the issued bind code')
        if (!trustedOrigin) {
          const message = '当前 Studio 地址不是 HTTPS，不能用来连接其他电脑。请通过 HTTPS 打开 Studio 后重新复制安装命令。'
          const rejection = operatingSystem === 'windows'
            ? `throw '${message}'\n`
            : `printf '%s\\n' '${message}' >&2\nexit 1\n`
          assert(script === rejection, 'untrusted origin must fail with only the HTTPS warning')
          continue
        }
        const installerPath = operatingSystem === 'windows' ? 'ps1' : 'sh'
        const versionMatch = script.match(/https:\/\/raw\.githubusercontent\.com\/fengwk\/kk-studio\/v([^/]+)\/scripts\/daemon\/install\.(sh|ps1)/)
        assert(versionMatch && versionMatch[2] === installerPath, 'install script must download the official OS-specific versioned installer')
        assertWrapperSelector(script, selector, operatingSystem)
        if (operatingSystem === 'windows') {
          assert(script.includes(`-Command install -Env $selector -Version '${versionMatch[1]}' -Studio '${origin}'`), 'Windows script must invoke install with the pinned selector, version and Studio origin')
        } else {
          assert(script.includes(`install --env "$selector" --version '${versionMatch[1]}' --studio '${origin}'`), 'Unix script must invoke install with the pinned selector, version and Studio origin')
        }
        assert(!/daemonToken|KK_STUDIO_BIND_CODE/.test(script), 'install script must not contain credentials or read the bind code')
        assert(!script.includes('kk-cli daemon bind'), 'install script must leave binding to the official installer')
        assert(!script.includes('daemonConfig') && !script.includes(daemonConfig.bashExecutable), 'install script must not contain saved configuration')
      }

      assert(typeof created.name === 'string' && created.name.length > 0, 'created Environment must include its name')
      // Replace a still-pending code, then redeem only the replacement.
      const { json: secondCode, headers: secondHeaders } = await ctx.call(
        'POST',
        `${environmentPath}/bind-codes`,
        { expectedVersion: version },
      )
      assertNoStore(secondHeaders, 'replacement bind code')
      assert(typeof secondCode.code === 'string' && secondCode.code.length > 0 && secondCode.code !== issued.code, 'reissue must replace the pending code')
      assertExpiresNearThirtyMinutes(secondCode.expiresAt, Date.now())
      await expectProblem(
        () => ctx.callAnonymous('POST', '/api/daemon/bind', { environmentId, bindCode: issued.code }),
        { status: 401, code: 'BIND_CODE_INVALID' },
      )

      await expectProblem(
        () => ctx.callAnonymous('POST', '/api/daemon/bind', { environmentId: selector, bindCode: secondCode.code }),
        { status: 401, code: 'BIND_CODE_INVALID' },
      )
      const bindRequest = { environmentId, bindCode: secondCode.code }
      const { status: bindStatus, json: bound, headers: bindResponseHeaders } = await ctx.callAnonymous(
        'POST',
        '/api/daemon/bind',
        bindRequest,
      )
      assert(bindStatus === 200, `bind endpoint must return HTTP 200, got ${bindStatus}`)
      assertNoStore(bindResponseHeaders, 'bind response')
      assertExactFields(bound, ['deploymentId', 'environmentId', 'environmentName', 'daemonToken', 'studioPublicKey'], 'bind response')
      assert(bound.deploymentId === identity.deploymentId, 'bind response must identify the same deployment as the installation selector')
      assert(bound.environmentId === environmentId, 'bind response must identify the requested Environment')
      assert(bound.environmentName === created.name, 'bind response must return the Environment name')
      assert(typeof bound.daemonToken === 'string' && bound.daemonToken.length > 0, 'bind response must include a daemon token')
      assert(typeof bound.studioPublicKey === 'string', 'bind response must include the Studio public key')
      const publicKeyBytes = Buffer.from(bound.studioPublicKey, 'base64')
      assert(publicKeyBytes.length === 32, 'Studio public key must decode to 32 bytes')
      assert(publicKeyBytes.toString('base64') === bound.studioPublicKey, 'Studio public key must use canonical Base64')
      await expectProblem(
        () => ctx.callAnonymous('POST', '/api/daemon/bind', bindRequest),
        { status: 401, code: 'BIND_CODE_INVALID' },
      )

      const { json: afterBind } = await ctx.call('GET', environmentPath)
      assert(BigInt(afterBind.version) === BigInt(version) + 1n, 'only successful redemption advances the environment version')

      for (const operatingSystem of ['linux', 'macos', 'windows']) {
        const { json: script, headers } = await ctx.callAnonymous(
          'GET',
          `${environmentPath}/uninstall-script?os=${operatingSystem}`,
        )
        assert(typeof script === 'string' && script.length > 0, 'uninstall script must be non-empty text')
        assertPlainText(headers, 'uninstall script')
        assertNoStore(headers, 'uninstall script')
        assertUninstallScript(script, {
          selector,
          secrets: [issued.code, secondCode.code, note, daemonConfig.bashExecutable, bound.daemonToken, bound.studioPublicKey],
          operatingSystem,
        })
      }
      await expectProblem(() => ctx.callAnonymous('GET', `${environmentPath}/uninstall-script`), { status: 400, code: 'validation' })
      await expectProblem(() => ctx.callAnonymous('GET', `${environmentPath}/uninstall-script?os=solaris`), { status: 400, code: 'validation' })
    } finally {
      await deleteEnvironmentFixture(ctx, environmentId)
    }
  },
})
