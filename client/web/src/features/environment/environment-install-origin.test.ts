import { describe, expect, it } from 'vitest'
import { isTrustedDaemonOrigin, studioHostOrigin } from './environment-install-origin'

describe('isTrustedDaemonOrigin', () => {
  it.each([
    'https://studio.example.com',
    'HTTPS://studio.example.com',
    'http://localhost:3000',
    'http://LOCALHOST:3000',
    'http://127.0.0.1:3000',
    'http://127.23.4.5:3000',
    'http://[::1]:3000',
    'http://[::ffff:127.0.0.1]:3000',
    'http://[::ffff:7f00:1]:3000',
  ])('accepts %s', (origin) => {
    expect(isTrustedDaemonOrigin(origin)).toBe(true)
  })

  it.each([
    'http://example.com:3000',
    'http://192.168.1.2:8080',
    'http://127.1:8080',
    'https://studio.example.com/path',
    'https://user@studio.example.com',
    'http://126.0.0.1:3000',
    'http://128.0.0.1:3000',
    'http://[::2]:3000',
    'http://[::ffff:8000:1]:3000',
    'ftp://localhost:3000',
    'not an origin',
  ])('rejects %s', (origin) => {
    expect(isTrustedDaemonOrigin(origin)).toBe(false)
  })
})

describe('studioHostOrigin', () => {
  it('uses HTTP localhost and omits its default port', () => {
    expect(studioHostOrigin('')).toBe('http://localhost')
    expect(studioHostOrigin('80')).toBe('http://localhost')
    expect(studioHostOrigin('5173')).toBe('http://localhost:5173')
  })
})
