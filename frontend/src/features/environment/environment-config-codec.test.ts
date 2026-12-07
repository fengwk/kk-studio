import { describe, expect, it } from 'vitest'
import {
  compareEnvironmentVersions,
  EnvironmentConfigValidationError,
  validateDaemonConfig,
  validateEnvironmentName,
  validateEnvironmentNote,
} from '@/features/environment/environment-config-codec'
import type { DaemonConfigDTO } from '@/shared/api/generated/contracts'

const config = (): DaemonConfigDTO => ({
  bashExecutable: "/bin/汉字 '$`",
  lsp: {
    servers: {
      'server-1': {
        command: ['~/server', "quote' \"$`"],
        extensions: [' .java'],
        rootMarkers: ['pom.xml'],
        firstMatchMarkers: ['.git'],
      },
    },
  },
  proxyUrl: null,
})

describe('validateDaemonConfig', () => {
  it.each([1, 128])('accepts local session concurrency boundary %i', (maxConcurrentSessions) => {
    expect(validateDaemonConfig({ localAgent: { maxConcurrentSessions } }).localAgent)
      .toEqual({ maxConcurrentSessions })
  })

  it.each([0, 129, 1.5])('rejects local session concurrency %s', (maxConcurrentSessions) => {
    expect(() => validateDaemonConfig({ localAgent: { maxConcurrentSessions } }))
      .toThrow(/daemonConfig\.localAgent/)
  })
  it('normalizes proxy, extension case and marker whitespace like the Java codec', () => {
    expect(
      validateDaemonConfig({
        bashExecutable: ' bash ',
        lsp: {
          servers: {
            Jdtls: {
              command: [' jdtls '],
              extensions: [' .JAVA '],
              rootMarkers: [' pom.xml '],
              firstMatchMarkers: ['.git'],
            },
          },
        },
        proxyUrl: 'http://127.0.0.1:7890/',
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
          },
        },
      },
      proxyUrl: 'http://127.0.0.1:7890',
    })
  })

  it('preserves explicit proxy ports and host case so a canonical card is idempotent', () => {
    const canonical = validateDaemonConfig({ proxyUrl: 'http://Proxy.Example:80' })
    expect(canonical).toEqual({
      bashExecutable: null,
      lsp: null,
      proxyUrl: 'http://Proxy.Example:80',
    })
    expect(validateDaemonConfig(canonical)).toEqual(canonical)
  })

  it('treats null and blank proxy values as explicit direct and keeps bash optional', () => {
    expect(
      validateDaemonConfig({ proxyUrl: '' }),
    ).toEqual({
      bashExecutable: null,
      lsp: null,
      proxyUrl: null,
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
        lsp: {
          servers: {
            server: { command: ['x'], extensions: [' .TS '] },
          },
        },
      }).lsp?.servers.server,
    ).toEqual({
      command: ['x'],
      extensions: ['.ts'],
      rootMarkers: [],
      firstMatchMarkers: [],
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
    'preserves the valid LSP server id %s as an own JSON field',
    (id) => {
      const normalized = validateDaemonConfig({
        proxyUrl: null,
        lsp: {
          servers: Object.fromEntries([
            [id, { command: ['server'], extensions: ['.ts'] }],
          ]) as NonNullable<DaemonConfigDTO['lsp']>['servers'],
        },
      })
      const servers = normalized.lsp!.servers
      expect(Object.getPrototypeOf(servers)).toBeNull()
      expect(Object.hasOwn(servers, id)).toBe(true)
      expect(Object.keys(JSON.parse(JSON.stringify(servers)))).toEqual([id])
      expect(servers[id]).toEqual({
        command: ['server'],
        extensions: ['.ts'],
        rootMarkers: [],
        firstMatchMarkers: [],
      })
    },
  )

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

  it('compares canonical decimal versions without Number precision loss', () => {
    expect(compareEnvironmentVersions('9', '10')).toBe(-1)
    expect(compareEnvironmentVersions('10', '10')).toBe(0)
    expect(compareEnvironmentVersions('9007199254740993', '9007199254740992')).toBe(1)
    expect(compareEnvironmentVersions('01', '1')).toBeNull()
    expect(compareEnvironmentVersions('-1', '1')).toBeNull()
  })
})
