import { assertDecimalVersion, httpJson } from './http.mjs'

const DEPLOYMENT_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

export function requireEnvironmentId(value) {
  if (typeof value !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value) || BigInt(value) > 9223372036854775807n) {
    throw new Error('a canonical positive int64 Environment ID is required')
  }
  return value
}

export function environmentSelector(deploymentId, environmentId) {
  if (typeof deploymentId !== 'string' || !DEPLOYMENT_ID.test(deploymentId)) {
    throw new Error('Studio returned an invalid deployment ID')
  }
  return `${deploymentId}.${requireEnvironmentId(environmentId)}`
}

/** Only the numeric Environment ID belongs in the control-plane HTTP resource path. */
export async function issueEnvironmentBindCode(baseUrl, environmentId) {
  const resource = `/api/platform/environments/${requireEnvironmentId(environmentId)}`
  const { json: environment } = await httpJson(baseUrl, 'GET', resource)
  if (environment?.id !== environmentId) throw new Error('Studio returned a different Environment ID')
  assertDecimalVersion(environment.version)
  const { json } = await httpJson(baseUrl, 'POST', `${resource}/bind-codes`, {
    expectedVersion: environment.version,
  })
  const code = json?.code
  if (typeof code !== 'string' || !/^[A-Za-z0-9_-]+$/.test(code)) throw new Error('invalid bind code')
  return code
}
