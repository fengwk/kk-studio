import { describe, expect, it } from 'vitest'
import {
  EnvironmentConfigValidationError,
  validateDaemonConfig,
  validateEnvironmentName,
  validateEnvironmentNote,
} from '@/features/environment/environment-config-codec'
import type { DaemonConfigDTO } from '@/shared/api/generated/contracts'

type LspServer = NonNullable<DaemonConfigDTO['lsp']>['servers'][string]
type McpServer = NonNullable<DaemonConfigDTO['mcpServers']>[string]

const lspServer = (server: Pick<LspServer, 'command' | 'extensions'> & Partial<LspServer>): LspServer => ({
  enabled: true,
  rootMarkers: [],
  firstMatchMarkers: [],
  env: {},
  ...server,
})

const mcpServer = (server: Pick<McpServer, 'type'> & Partial<McpServer>): McpServer => ({
  enabled: true,
  description: null,
  timeoutSeconds: null,
  cwd: null,
  includeTools: [],
  excludeTools: [],
  ...server,
})

const config = (): DaemonConfigDTO => ({
  bashExecutable: "/bin/汉字 '$`",
  lsp: {
    servers: {
      'server-1': lspServer({
        command: ['~/server', "quote' \"$`"],
        extensions: [' .java'],
        rootMarkers: ['pom.xml'],
        firstMatchMarkers: ['.git'],
      }),
    },
  },
  proxyUrl: null,
  builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
})

describe('validateDaemonConfig', () => {
  it('defaults builtin agent paths when absent, preserves an explicit empty list and order', () => {
    expect(validateDaemonConfig({} as unknown as DaemonConfigDTO).builtinAgentsMdPaths).toEqual(['~/.agents/AGENTS.md'])
    expect(validateDaemonConfig({ builtinAgentsMdPaths: [] }).builtinAgentsMdPaths).toEqual([])
    const paths = [
      '/etc/agents.md', '~/.agents/AGENTS.md', '~\\.agents\\AGENTS.md', '~',
      '$HOME', '$HOME\\agents.md', '${HOME}', '${HOME}/agents.md',
      'C:\\agents.md', '\\\\server\\share\\AGENTS.md',
    ]
    expect(validateDaemonConfig({ builtinAgentsMdPaths: paths }).builtinAgentsMdPaths).toEqual(paths)
    const maximum = Array.from({ length: 16 }, (_, index) => `/agents-${index}`)
    expect(validateDaemonConfig({ builtinAgentsMdPaths: maximum }).builtinAgentsMdPaths).toEqual(maximum)
    const maximumLengthPath = `/${'x'.repeat(4095)}`
    expect(validateDaemonConfig({ builtinAgentsMdPaths: [maximumLengthPath] }).builtinAgentsMdPaths)
      .toEqual([maximumLengthPath])
  })

  it.each([
    [null, 'daemonConfig.builtinAgentsMdPaths'],
    ['~/.agents/AGENTS.md', 'daemonConfig.builtinAgentsMdPaths'],
    [1, 'daemonConfig.builtinAgentsMdPaths'],
    [{}, 'daemonConfig.builtinAgentsMdPaths'],
    [[1], 'daemonConfig.builtinAgentsMdPaths[0]'],
    [['/agents', '/agents'], 'daemonConfig.builtinAgentsMdPaths[1]'],
    [['relative.md'], 'daemonConfig.builtinAgentsMdPaths[0]'],
    [['/bad\ud800'], 'daemonConfig.builtinAgentsMdPaths[0]'],
    [[''], 'daemonConfig.builtinAgentsMdPaths[0]'],
    [['/a\u0001'], 'daemonConfig.builtinAgentsMdPaths[0]'],
    [Array.from({ length: 17 }, (_, index) => `/agents-${index}`), 'daemonConfig.builtinAgentsMdPaths'],
    [[`/${'x'.repeat(4096)}`], 'daemonConfig.builtinAgentsMdPaths[0]'],
  ])('rejects invalid builtin agent paths %#', (builtinAgentsMdPaths, field) => {
    expect(() => validateDaemonConfig({ builtinAgentsMdPaths } as unknown as DaemonConfigDTO))
      .toThrow(`Invalid ${field}`)
  })

  it.each([1, 128])('accepts local session concurrency boundary %i', (maxConcurrentSessions) => {
    expect(validateDaemonConfig({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions } }).localAgent)
      .toEqual({ maxConcurrentSessions })
  })

  it.each([0, 129, 1.5])('rejects local session concurrency %s', (maxConcurrentSessions) => {
    expect(() => validateDaemonConfig({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], localAgent: { maxConcurrentSessions } }))
      .toThrow(/daemonConfig\.localAgent/)
  })
  it('normalizes proxy, extension case and marker whitespace like the Java codec', () => {
    expect(
      validateDaemonConfig({
        bashExecutable: ' bash ',
        lsp: {
          servers: {
            Jdtls: lspServer({
              command: [' jdtls '],
              extensions: [' .JAVA '],
              rootMarkers: [' pom.xml '],
              firstMatchMarkers: ['.git'],
            }),
          },
        },
        proxyUrl: 'http://127.0.0.1:7890/',
        builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
      }),
    ).toEqual({
      bashExecutable: ' bash ',
      lsp: {
        servers: {
          Jdtls: {
            command: [' jdtls '],
            extensions: ['.java'],
            rootMarkers: ['pom.xml'],
            firstMatchMarkers: ['.git'],
            enabled: true,
            env: {},
          },
        },
      },
      proxyUrl: 'http://127.0.0.1:7890',
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    })
  })

  it('preserves explicit proxy ports and host case so a canonical card is idempotent', () => {
    const canonical = validateDaemonConfig({ proxyUrl: 'http://Proxy.Example:80', builtinAgentsMdPaths: ['~/.agents/AGENTS.md'] })
    expect(canonical).toEqual({
      bashExecutable: null,
      lsp: null,
      proxyUrl: 'http://Proxy.Example:80',
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    })
    expect(validateDaemonConfig(canonical)).toEqual(canonical)
  })

  it('treats null and blank proxy values as explicit direct and keeps bash optional', () => {
    expect(
      validateDaemonConfig({ proxyUrl: '', builtinAgentsMdPaths: ['~/.agents/AGENTS.md'] }),
    ).toEqual({
      bashExecutable: null,
      lsp: null,
      proxyUrl: null,
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    })
    expect(validateDaemonConfig(config()).bashExecutable).toBe("/bin/汉字 '$`")
  })

  it.each([
    'https://127.0.0.1:7890',
    'http://host',
    'http://host:0',
    'http://host:99999',
    'http://user:pass@host:7890',
    'http://user:@host:7890',
    'http://@host:7890',
    'http://host:7890/path',
    'http://host:7890?x',
    'http://host:7890#x',
    'http://host:7890?',
    'http://host:7890#',
    'http://host:7890/?',
    'http://host:7890/#',
    'http://host:abc',
    'http://例え.jp:7890',
    'http://host:7890 /',
  ])('rejects proxy %s', (proxyUrl) => {
    expect(() => validateDaemonConfig({ ...config(), proxyUrl })).toThrow(
      /daemonConfig\.proxyUrl/,
    )
  })

  it('accepts proxy and MCP HTTP URLs at 2048 UTF-16 code units and rejects 2049', () => {
    const proxyAtLimit = `http://${'a'.repeat(2048 - 'http://:8080'.length)}:8080`
    expect(validateDaemonConfig({ ...config(), proxyUrl: proxyAtLimit }).proxyUrl).toBe(proxyAtLimit)
    expect(() => validateDaemonConfig({
      ...config(), proxyUrl: `http://${'a'.repeat(2048 - 'http://:8080'.length)}x:8080`,
    })).toThrow('daemonConfig.proxyUrl')

    const mcpUrlAtLimit = `https://${'a'.repeat(2048 - 'https://.example/mcp'.length)}.example/mcp`
    const httpServer = (url: string) => ({
      ...config(),
      mcpServers: { search: mcpServer({ type: 'http', url }) },
    })
    expect(validateDaemonConfig(httpServer(mcpUrlAtLimit)).mcpServers?.search?.url).toBe(mcpUrlAtLimit)
    expect(() => validateDaemonConfig(httpServer(`${mcpUrlAtLimit}x`))).toThrow(
      'daemonConfig.mcpServers.search.url',
    )
    // Path keeps emoji length measurable on both sides (non-ASCII authority is rejected anyway).
    const emojiUrl = `https://a.example/${'😀'.repeat((2048 - 'https://a.example/'.length) / 2)}`
    expect(emojiUrl.length).toBe(2048)
    expect(validateDaemonConfig(httpServer(emojiUrl)).mcpServers?.search?.url).toBe(emojiUrl)

    // Proxy limit checks normalized http://host:port; MCP URL limit checks raw value (matching Java codec).
    const proxyRawWithSlash = `${proxyAtLimit}/`
    expect(proxyRawWithSlash.length).toBe(2049)
    expect(validateDaemonConfig({ ...config(), proxyUrl: proxyRawWithSlash }).proxyUrl).toBe(proxyAtLimit)
    const mcpWithSlashAtRawLimit = `${mcpUrlAtLimit.slice(0, 2047)}/`
    expect(mcpWithSlashAtRawLimit.length).toBe(2048)
    expect(validateDaemonConfig(httpServer(mcpWithSlashAtRawLimit)).mcpServers?.search?.url).toBe(mcpWithSlashAtRawLimit)
  })

  it('matches Java 128 MCP server limit even outside the UI add button', () => {
    const many = Object.fromEntries(Array.from({ length: 128 }, (_, i) => [
      `s${i}`, mcpServer({ type: 'http', url: 'https://mcp.example.com/mcp' }),
    ]))
    expect(Object.keys(validateDaemonConfig({ ...config(), mcpServers: many }).mcpServers ?? {})).toHaveLength(128)
    expect(() => validateDaemonConfig({
      ...config(), mcpServers: { ...many, overflow: mcpServer({ type: 'http', url: 'https://mcp.example.com/mcp' }) },
    })).toThrow('daemonConfig.mcpServers')
  })

  it('rejects invalid top-level values without echoing them', () => {
    const cases: unknown[] = [
      { ...config(), extra: 'value' },
      { ...config(), studioUrl: 'https://host' },
      { ...config(), bashExecutable: 'a\nb' },
      { ...config(), bashExecutable: '  ' },
      { ...config(), proxyUrl: 'http://a:1\n' },
      null,
      [],
    ]
    for (const value of cases) {
      expect(() => validateDaemonConfig(value as DaemonConfigDTO)).toThrow(
        /^Invalid /,
      )
    }
  })

  it.each([
    null,
    [],
    {},
    { command: [] },
    { command: [''] },
    { command: [1] },
    { command: ['x'], extensions: 'bad' },
    { command: ['x'], extensions: ['.'] },
    { command: ['x'], extensions: ['java'] },
    { command: ['x'], extensions: ['.a/b'] },
    { command: ['x'], extensions: ['.a', ''] },
    { command: ['x'], extensions: ['.a'], unknown: [] },
    { command: ['x'], extensions: ['.a'], initializationOptions: {} },
    { command: ['x'], extensions: ['.a'], settings: {} },
    { command: ['x'], extensions: [`.${'x'.repeat(4096)}`] },
    { command: ['x'], extensions: ['.a'], rootMarkers: ['..'] },
    { command: ['x'], extensions: ['.a'], rootMarkers: ['.'] },
    { command: ['x'], extensions: ['.a'], rootMarkers: ['a//b'] },
    { command: ['x'], extensions: ['.a'], rootMarkers: ['a:'] },
    { command: ['x'], extensions: ['.a'], rootMarkers: ['/pom'] },
    { command: ['x'], extensions: ['.a'], firstMatchMarkers: ['C:\\pom'] },
    { command: ['x'], extensions: ['.a'], firstMatchMarkers: 'bad' },
  ])('rejects malformed LSP server %#', (server) => {
    expect(() =>
      validateDaemonConfig({
        ...config(),
        lsp: { servers: { server } } as unknown as DaemonConfigDTO['lsp'],
      }),
    ).toThrow(/^Invalid /)
  })

  it('keeps command and extensions required while markers stay optional', () => {
    expect(
      validateDaemonConfig({
        ...config(),
        lsp: { servers: { server: { command: ['x'], extensions: [' .TS '] } } } as unknown as DaemonConfigDTO['lsp'],
      }).lsp?.servers.server,
    ).toEqual({
      command: ['x'],
      extensions: ['.ts'],
      rootMarkers: [],
      firstMatchMarkers: [],
      enabled: true,
      env: {},
    })
  })

  it.each([
    { command: ['x'] },
    { command: ['x'], extensions: null },
    { command: ['x'], extensions: [] },
  ])('rejects omitted, null or empty extensions %#', (server) => {
    expect(() =>
      validateDaemonConfig({
        ...config(),
        lsp: { servers: { server } } as unknown as DaemonConfigDTO['lsp'],
      }),
    ).toThrow(/daemonConfig\.lsp\.servers\.server\.extensions$/)
  })

  it.each(['__proto__', 'constructor', 'toString'])(
    'preserves the valid LSP server id %s as an own field',
    (id) => {
      const normalized = validateDaemonConfig({
        proxyUrl: null,
        lsp: {
          servers: Object.fromEntries([
            [id, { command: ['server'], extensions: ['.ts'] }],
          ]) as unknown as NonNullable<DaemonConfigDTO['lsp']>['servers'],
        },
      } as unknown as DaemonConfigDTO)
      const servers = normalized.lsp!.servers
      expect(Object.getPrototypeOf(servers)).toBeNull()
      expect(Object.hasOwn(servers, id)).toBe(true)
      expect(Object.keys(JSON.parse(JSON.stringify(servers)))).toEqual([id])
      expect(servers[id]).toEqual({
        command: ['server'],
        extensions: ['.ts'],
        rootMarkers: [],
        firstMatchMarkers: [],
        enabled: true,
        env: {},
      })
    },
  )

  it('validates LSP server additions and emits defaults', () => {
    const server = validateDaemonConfig(({ lsp: { servers: { x: { command: ['x'], extensions: ['.x'] } } } } as unknown as DaemonConfigDTO)).lsp!.servers.x
    expect(server).toMatchObject({ enabled: true, env: {} })
    expect(validateDaemonConfig({ lsp: { servers: { x: {
      command: ['x'], extensions: ['.x'], enabled: false, env: { A: '', _B: 'ok' },
    } } }, builtinAgentsMdPaths: [] }).lsp!.servers.x).toMatchObject({
      enabled: false, env: { A: '', _B: 'ok' },
    })
  })

  it('accepts LSP environment boundaries', () => {
    const key = `${'A'.repeat(255)}_`
    const env = { [key]: 'x'.repeat(4096) }
    const server = validateDaemonConfig({ lsp: { servers: { x: {
      command: ['x'], extensions: ['.x'], env,
    } } } } as unknown as DaemonConfigDTO).lsp!.servers.x
    expect(server.env).toEqual(env)
    expect(server.enabled).toBe(true)
  })

  it.each([
    [{ enabled: 'false' }, 'enabled'],
    [{ env: { 'bad-key': 'x' } }, 'env.bad-key'],
    [{ env: { A: 'x\n' } }, 'env.A'],
    [{ env: { A: 'x'.repeat(4097) } }, 'env.A'],
    [{ env: Object.fromEntries(Array.from({ length: 65 }, (_, index) => [`A${index}`, 'x'])) }, 'env'],
  ])('rejects malformed LSP additions %#', (fields, field) => {
    expect(() => validateDaemonConfig({ lsp: { servers: { x: { command: ['x'], extensions: ['.x'], ...fields } } } } as unknown as DaemonConfigDTO))
      .toThrow(`Invalid daemonConfig.lsp.servers.x.${field}`)
  })

  it('rejects empty, invalid and unknown LSP shapes', () => {
    for (const lsp of [
      { servers: {} },
      { servers: [] },
      { servers: { 'bad id': { command: ['x'], extensions: ['.a'] } } },
      { servers: {}, other: true },
    ]) {
      expect(() =>
        validateDaemonConfig({
          ...config(),
          lsp: lsp as unknown as DaemonConfigDTO['lsp'],
        }),
      ).toThrow(/^Invalid /)
    }
  })

  it('normalizes MCP fields and preserves stdio and HTTP transport shapes', () => {
    expect(validateDaemonConfig({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], mcpServers: {
      local: mcpServer({ type: 'stdio', command: 'node', args: ['server.js'], cwd: '~/work', description: '  Local server  ', timeoutSeconds: 1, includeTools: ['read'] }),
      remote: mcpServer({ type: 'http', url: 'https://mcp.example.com/mcp', timeoutSeconds: 3600 }),
    } }).mcpServers).toEqual({
      local: { type: 'stdio', command: 'node', args: ['server.js'], enabled: true, description: 'Local server', timeoutSeconds: 1, cwd: '~/work', includeTools: ['read'], excludeTools: [] },
      remote: { type: 'http', url: 'https://mcp.example.com/mcp', enabled: true, description: null, timeoutSeconds: 3600, cwd: null, includeTools: [], excludeTools: [] },
    })
  })

  it('accepts MCP maximum field boundaries', () => {
    const cwd = `/${'x'.repeat(4095)}`
    const includeTools = Array.from({ length: 128 }, (_, index) => `tool${index}`)
    const normalized = validateDaemonConfig({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md'], mcpServers: { x: mcpServer({
      type: 'stdio', command: 'x', cwd, description: 'x'.repeat(200), timeoutSeconds: 3600,
      includeTools, excludeTools: ['X'.repeat(256)],
    }) } }).mcpServers!.x
    expect(normalized).toMatchObject({ cwd, description: 'x'.repeat(200), timeoutSeconds: 3600, includeTools, excludeTools: ['X'.repeat(256)] })
  })

  it.each([
    [{ enabled: 1 }, 'enabled'],
    [{ description: 'line\nbreak' }, 'description'],
    [{ description: 'x'.repeat(201) }, 'description'],
    [{ timeoutSeconds: 0 }, 'timeoutSeconds'],
    [{ timeoutSeconds: 1.5 }, 'timeoutSeconds'],
    [{ timeoutSeconds: 3601 }, 'timeoutSeconds'],
    [{ cwd: 'relative/path' }, 'cwd'],
    [{ cwd: '~other/path' }, 'cwd'],
    [{ cwd: '/x\ny' }, 'cwd'],
    [{ includeTools: ['read', 'read'] }, 'includeTools[1]'],
    [{ excludeTools: [' '] }, 'excludeTools[0]'],
    [{ includeTools: Array.from({ length: 129 }, (_, index) => `tool${index}`) }, 'includeTools'],
    [{ includeTools: ['x'.repeat(257)] }, 'includeTools[0]'],
    [{ unknown: true }, ''],
  ])('rejects malformed MCP fields %#', (fields, field) => {
    const expected = field ? `Invalid daemonConfig.mcpServers.x.${field}` : 'Invalid daemonConfig.mcpServers.x'
    expect(() => validateDaemonConfig({ mcpServers: { x: { type: 'stdio', command: 'x', ...fields } } } as unknown as DaemonConfigDTO))
      .toThrow(expected)
  })
})

describe('card identity and note validation', () => {
  it('accepts a canonical name and rejects surrounding whitespace, slash and overlength', () => {
    expect(validateEnvironmentName('local-dev')).toBe('local-dev')
    expect(validateEnvironmentName('a'.repeat(64))).toBe('a'.repeat(64))
    for (const name of ['', '  ', ' a', 'a ', 'a/b', 'a'.repeat(65), 'a\nb']) {
      expect(() => validateEnvironmentName(name)).toThrow(EnvironmentConfigValidationError)
    }
  })

  it('normalizes blank notes to null and preserves 512 characters', () => {
    expect(validateEnvironmentNote('')).toBeNull()
    expect(validateEnvironmentNote('   ')).toBeNull()
    expect(validateEnvironmentNote('  hi  ')).toBe('hi')
    expect(validateEnvironmentNote('x'.repeat(512))).toBe('x'.repeat(512))
    for (const note of ['x'.repeat(513), 'a\nb', '\u0085', 'x\u2028y']) {
      expect(() => validateEnvironmentNote(note)).toThrow(EnvironmentConfigValidationError)
    }
  })
})
