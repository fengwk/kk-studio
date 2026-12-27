import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import test from 'node:test'

import { isStudioSessionCookie, loginE2eStudio, sessionCookie } from '../../../../../deploy/reliability/e2e-studio-login.mjs'

const automationToken = `automation.${'aB0_-'.repeat(9).slice(0, 43)}`

test('E2E Studio login accepts the automation-prefixed token in HttpOnly session cookies', async (t) => {
  for (const baseUrl of ['http://127.0.0.1:18080', 'https://studio.example.com']) {
    const name = new URL(baseUrl).protocol === 'https:' ? '__Host-studio_session' : 'studio_session'
    const cookie = `${name}=${automationToken}`
    assert.equal(isStudioSessionCookie(cookie, baseUrl), true)
    assert.equal(sessionCookie(new Headers({ 'set-cookie': `${cookie}; Path=/; HttpOnly; SameSite=Strict` }), baseUrl), cookie)
  }
  assert.equal(isStudioSessionCookie('studio_session=automation.bad.token', 'http://127.0.0.1'), false)

  const server = createServer((request, response) => {
    if (request.url !== '/api/auth/login' || request.headers['x-studio-client'] !== 'automation') {
      response.writeHead(400).end()
      return
    }
    response.writeHead(200, {
      'Content-Type': 'application/json',
      'Set-Cookie': `studio_session=${automationToken}; Path=/; HttpOnly; SameSite=Strict`,
    }).end('{}')
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  t.after(() => new Promise((resolve) => server.close(resolve)))
  const origin = `http://127.0.0.1:${server.address().port}`
  assert.equal(await loginE2eStudio(origin), `studio_session=${automationToken}`)
})
