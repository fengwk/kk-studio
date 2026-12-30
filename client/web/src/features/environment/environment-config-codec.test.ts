import { describe, expect, it } from 'vitest'
import {
  EnvironmentConfigValidationError,
  validateDaemonConfig,
  variablePatch,
  validateEnvironmentName,
  validateEnvironmentNote,
} from '@/features/environment/environment-config-codec'
import type { EnvironmentDefinitionDTO } from '@/shared/api/generated/contracts'

const config = (): EnvironmentDefinitionDTO => ({
  localAgent: null,
  bashExecutable: "/bin/汉字 '$`",
  proxyUrl: null,
  builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
})

it('only keeps existing variables and rejects invalid replacements', () => {
  expect(variablePatch({ KEY: true }, [{ name: 'KEY', value: null }])).toBeUndefined()
  expect(() => variablePatch({}, [{ name: 'KEY', value: null }])).toThrow(/variables/)
  for (const value of ['***', ' padded', '汉'.repeat(1366)]) {
    expect(() => variablePatch({ KEY: true }, [{ name: 'KEY', value }])).toThrow(/variables/)
  }
})

describe('validateDaemonConfig', () => {
  it('defaults builtin agent paths when absent, preserves an explicit empty list and order', () => {
    expect(validateDaemonConfig({} as unknown as EnvironmentDefinitionDTO).builtinAgentsMdPaths).toEqual(['~/.agents/AGENTS.md'])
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
    expect(() => validateDaemonConfig({ builtinAgentsMdPaths } as unknown as EnvironmentDefinitionDTO))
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
  it('normalizes proxy like the Java codec', () => {
    expect(
      validateDaemonConfig({
        localAgent: null,
        bashExecutable: ' bash ',
        proxyUrl: 'http://127.0.0.1:7890/',
        builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
      }),
    ).toEqual({
      localAgent: null,
      bashExecutable: ' bash ',
      proxyUrl: 'http://127.0.0.1:7890',
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    })
  })

  it('preserves explicit proxy ports and host case so a canonical card is idempotent', () => {
    const canonical = validateDaemonConfig({ ...config(), bashExecutable: null, proxyUrl: 'http://Proxy.Example:80', builtinAgentsMdPaths: ['~/.agents/AGENTS.md'] })
    expect(canonical).toEqual({
      localAgent: null,
      bashExecutable: null,
      proxyUrl: 'http://Proxy.Example:80',
      builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
    })
    expect(validateDaemonConfig(canonical)).toEqual(canonical)
  })

  it('treats null and blank proxy values as explicit direct and keeps bash optional', () => {
    expect(
      validateDaemonConfig({ ...config(), bashExecutable: null, proxyUrl: '', builtinAgentsMdPaths: ['~/.agents/AGENTS.md'] }),
    ).toEqual({
      localAgent: null,
      bashExecutable: null,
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

  it('accepts proxy URLs at 2048 UTF-16 code units and rejects 2049', () => {
    const proxyAtLimit = `http://${'a'.repeat(2048 - 'http://:8080'.length)}:8080`
    expect(validateDaemonConfig({ ...config(), proxyUrl: proxyAtLimit }).proxyUrl).toBe(proxyAtLimit)
    expect(() => validateDaemonConfig({
      ...config(), proxyUrl: `http://${'a'.repeat(2048 - 'http://:8080'.length)}x:8080`,
    })).toThrow('daemonConfig.proxyUrl')

    const proxyRawWithSlash = `${proxyAtLimit}/`
    expect(proxyRawWithSlash.length).toBe(2049)
    expect(validateDaemonConfig({ ...config(), proxyUrl: proxyRawWithSlash }).proxyUrl).toBe(proxyAtLimit)
  })

  it('rejects invalid top-level values without echoing them', () => {
    const cases: unknown[] = [
      { ...config(), mcpServers: {} },
      { ...config(), extra: 'value' },
      { ...config(), studioUrl: 'https://host' },
      { ...config(), bashExecutable: 'a\nb' },
      { ...config(), bashExecutable: '  ' },
      { ...config(), proxyUrl: 'http://a:1\n' },
      null,
      [],
    ]
    for (const value of cases) {
      expect(() => validateDaemonConfig(value as EnvironmentDefinitionDTO)).toThrow(
        /^Invalid /,
      )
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
})
