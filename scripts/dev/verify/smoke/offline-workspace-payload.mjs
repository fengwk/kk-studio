import path from 'node:path'

/** Build the optional first message accepted by Chat Space session creation. */
export function buildOfflineSessionRequest({ title, environmentId, cwd, agentId, marker, ...unexpected }) {
  if (Object.keys(unexpected).length > 0) {
    throw new TypeError(`unexpected option: ${Object.keys(unexpected).join(', ')}`)
  }
  if (!path.isAbsolute(cwd) && !path.win32.isAbsolute(cwd)) {
    throw new TypeError('cwd must be absolute')
  }
  return {
    title,
    groupId: null,
    environmentId,
    workspaceMode: 'EXISTING',
    cwd,
    agentId,
    contents: [{ type: 'TEXT', text: marker }],
  }
}
