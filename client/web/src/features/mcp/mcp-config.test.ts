import { describe, expect, it } from 'vitest'
import { validateConfig } from './mcp-config'

describe('validateConfig', () => {
  it('checks raw URL length in UTF-16 code units', () => {
    const mcpUrlAtLimit = `https://${'a'.repeat(2048 - 'https://.example/mcp'.length)}.example/mcp`
    const httpServer = (url: string) => validateConfig({ type: 'http', url })
    expect(httpServer(mcpUrlAtLimit).url).toBe(mcpUrlAtLimit)
    expect(() => httpServer(`${mcpUrlAtLimit}x`)).toThrow(
      'config.url',
    )
    // Path keeps emoji length measurable on both sides (non-ASCII authority is rejected anyway).
    const emojiUrl = `https://a.example/${'😀'.repeat((2048 - 'https://a.example/'.length) / 2)}`
    expect(emojiUrl.length).toBe(2048)
    expect(httpServer(emojiUrl).url).toBe(emojiUrl)

    const mcpWithSlashAtRawLimit = `${mcpUrlAtLimit.slice(0, 2047)}/`
    expect(mcpWithSlashAtRawLimit.length).toBe(2048)
    expect(httpServer(mcpWithSlashAtRawLimit).url).toBe(mcpWithSlashAtRawLimit)
  })

  it('normalizes MCP fields and preserves stdio and HTTP transport shapes', () => {
    expect({
      local: validateConfig({ type: 'stdio', command: 'node', args: ['server.js'], cwd: '~/work', description: '  Local server  ', timeoutSeconds: 1, includeTools: ['read'] }),
      remote: validateConfig({ type: 'http', url: 'https://mcp.example.com/mcp', timeoutSeconds: 3600 }),
    }).toEqual({
      local: { type: 'stdio', command: 'node', args: ['server.js'], enabled: true, description: 'Local server', timeoutSeconds: 1, cwd: '~/work', includeTools: ['read'], excludeTools: [] },
      remote: { type: 'http', url: 'https://mcp.example.com/mcp', enabled: true, description: null, timeoutSeconds: 3600, cwd: null, includeTools: [], excludeTools: [] },
    })
  })

  it('accepts MCP maximum field boundaries', () => {
    const cwd = `/${'x'.repeat(4095)}`
    const includeTools = Array.from({ length: 128 }, (_, index) => `tool${index}`)
    const normalized = validateConfig({
      type: 'stdio', command: 'x', cwd, description: 'x'.repeat(200), timeoutSeconds: 3600,
      includeTools, excludeTools: ['X'.repeat(256)],
    })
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
    const expected = field ? `Invalid config.${field}` : 'Invalid config'
    expect(() => validateConfig({ type: 'stdio', command: 'x', ...fields }))
      .toThrow(expected)
  })
})
