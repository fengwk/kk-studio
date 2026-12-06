import { assert } from './http.mjs'

const SETTINGS_PATH = '/api/platform/settings'

/** Temporarily allow only the host loopback needed by a case-owned HTTP mock. */
export async function allowHostMockLoopback(ctx) {
  const original = await readSettings(ctx)
  const originalAllowedPrivateDestinations = original.backendNetwork.allowedPrivateDestinations
  await updateAllowlist(ctx, original, '127.0.0.1')

  let restored = false
  return async function restoreHostMockLoopback() {
    if (restored) return
    const latest = await readSettings(ctx)
    await updateAllowlist(ctx, latest, originalAllowedPrivateDestinations)
    restored = true
  }
}

async function readSettings(ctx) {
  const { json } = await ctx.call('GET', SETTINGS_PATH)
  assert(
    json && typeof json.version === 'string'
      && json.backendNetwork
      && typeof json.backendNetwork.allowedPrivateDestinations === 'string',
    'SystemSettings must expose a version and backendNetwork.allowedPrivateDestinations',
  )
  return json
}

async function updateAllowlist(ctx, settings, allowedPrivateDestinations) {
  const { status, json } = await ctx.call('PUT', SETTINGS_PATH, {
    tool: settings.tool,
    aiRuntime: settings.aiRuntime,
    environment: settings.environment,
    backendNetwork: { ...settings.backendNetwork, allowedPrivateDestinations },
    storageMedia: settings.storageMedia,
    mux: settings.mux,
    advanced: settings.advanced,
    expectedVersion: settings.version,
  })
  assert(status === 200, `SystemSettings update failed with HTTP ${status}`)
  assert(
    json?.backendNetwork?.allowedPrivateDestinations === allowedPrivateDestinations,
    'SystemSettings update did not return the requested outbound allowlist',
  )
}
