import { httpJson, listResults, loginStudio } from './http.mjs'

// The code mode's stdout is connected directly to kk-cli stdin. Never print response bodies.
const [mode, baseUrl, value, name] = process.argv.slice(2)
const environments = '/api/platform/environments'
try {
  await loginStudio(baseUrl)
  if (mode === 'environment') {
    const { json } = await httpJson(baseUrl, 'GET', environments)
    let environment = listResults(json).find((item) => item.name === name)
    if (!environment) {
      environment = (await httpJson(baseUrl, 'POST', environments, {
        name, daemonConfig: { studioUrl: value },
      })).json
    }
    if (!/^[0-9a-f-]{36}$/.test(environment.id)) throw new Error('invalid environment ID')
    process.stdout.write(`${environment.id}\n`)
  } else if (mode === 'code') {
    if (!/^[0-9a-f-]{36}$/.test(value)) throw new Error('invalid environment ID')
    const resource = `${environments}/${value}`
    const { json: environment } = await httpJson(baseUrl, 'GET', resource)
    const { json } = await httpJson(baseUrl, 'POST', `${resource}/bind-codes`, {
      expectedVersion: environment.version,
    })
    const code = json?.code
    if (typeof code !== 'string' || !/^[A-Za-z0-9_-]+$/.test(code)) throw new Error('invalid bind code')
    process.stdout.write(`${code}\n`)
  } else {
    throw new Error('invalid operation')
  }
} catch (error) {
  console.error(`Studio binding ${mode === 'code' ? 'code issuance' : 'environment lookup'} failed${error.status ? ` (HTTP ${error.status})` : ''}`)
  process.exitCode = 1
}
