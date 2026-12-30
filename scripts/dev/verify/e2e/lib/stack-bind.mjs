import { environmentSelector, issueEnvironmentBindCode, requireEnvironmentId } from './daemon-binding.mjs'
import { httpJson, listResults, loginStudio } from './http.mjs'

// The code mode's stdout is connected directly to kk-cli stdin. Never print response bodies.
const [mode, baseUrl, value] = process.argv.slice(2)
const environments = '/api/platform/environments'
try {
  if (mode === 'environment' && value) {
    await loginStudio(baseUrl)
    const { json: identity } = await httpJson(baseUrl, 'GET', '/api/auth/deployment')
    const { json } = await httpJson(baseUrl, 'GET', environments)
    let environment = listResults(json).find((item) => item.name === value)
    if (!environment) {
      environment = (await httpJson(baseUrl, 'POST', environments, {
        name: value, daemonConfig: {},
      })).json
    }
    process.stdout.write(`${environmentSelector(identity?.deploymentId, environment?.id)}\n`)
  } else if (mode === 'code') {
    const environmentId = requireEnvironmentId(value)
    await loginStudio(baseUrl)
    process.stdout.write(`${await issueEnvironmentBindCode(baseUrl, environmentId)}\n`)
  } else {
    throw new Error('invalid operation')
  }
} catch (error) {
  console.error(`Studio binding ${mode === 'code' ? 'code issuance' : 'environment lookup'} failed${error.status ? ` (HTTP ${error.status})` : ''}`)
  process.exitCode = 1
}
