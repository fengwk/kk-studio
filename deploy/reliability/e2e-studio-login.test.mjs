import assert from 'node:assert/strict'
import test from 'node:test'

import { isStudioSessionCookie, sessionCookie } from './e2e-studio-login.mjs'

const headers = (setCookie) => new Headers({ 'Set-Cookie': setCookie })

test('Studio login accepts the HTTP session cookie only for HTTP origins', () => {
  const cookie = 'studio_session=fixture-token'
  assert.equal(sessionCookie(headers(`${cookie}; Path=/; HttpOnly; SameSite=Strict`), 'http://studio.test'), cookie)
  assert.equal(isStudioSessionCookie(cookie, 'http://studio.test'), true)
  assert.equal(isStudioSessionCookie('__Host-studio_session=fixture-token', 'http://studio.test'), false)
})

test('Studio login accepts the host-prefixed session cookie only for HTTPS origins', () => {
  const cookie = '__Host-studio_session=fixture-token'
  assert.equal(sessionCookie(headers(`${cookie}; Path=/; HttpOnly; Secure; SameSite=Strict`), 'https://studio.test'), cookie)
  assert.equal(isStudioSessionCookie(cookie, 'https://studio.test'), true)
  assert.equal(isStudioSessionCookie('studio_session=fixture-token', 'https://studio.test'), false)
})

test('Studio login still requires an HttpOnly session cookie with a valid token', () => {
  assert.throws(
    () => sessionCookie(headers('studio_session=fixture-token; Path=/'), 'http://studio.test'),
    /HttpOnly Studio session cookie/,
  )
  assert.throws(
    () => sessionCookie(headers('studio_session=bad.token; Path=/; HttpOnly'), 'http://studio.test'),
    /HttpOnly Studio session cookie/,
  )
})
